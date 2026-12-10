package dev.restudio.go

import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.util.TextRange
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.core.sdk.Platform
import dev.restudio.core.sdk.ToolRegistry
import dev.restudio.core.sdk.install.InstallRecipe
import dev.restudio.go.lint.GolangciLint
import dev.restudio.go.lint.GolangciLintAnnotator
import dev.restudio.go.sdk.GoTools
import java.nio.file.Files
import java.nio.file.Path

class GolangciLintTest : BasePlatformTestCase() {
  fun `test the plugin registers golangci-lint with a download for each platform`() {
    assertSame(GoTools.GOLANGCI_LINT, ToolRegistry.find("golangci-lint"))
    assertEquals(Platform.entries.toSet(), GoTools.GOLANGCI_LINT_DOWNLOADS.keys)
    for ((platform, recipe) in GoTools.GOLANGCI_LINT_DOWNLOADS) {
      assertEquals(InstallRecipe.Archive.TAR, recipe.archive)
      assertEquals(64, recipe.checksum.length)
      assertTrue(recipe.url, recipe.url.endsWith(".tar.gz"))
      assertEquals(recipe.fileName.removeSuffix(".tar.gz") + "/golangci-lint", recipe.executable)
      val name = when (platform) {
        Platform.MAC_ARM64 -> "darwin-arm64"
        Platform.MAC_X64 -> "darwin-amd64"
        Platform.LINUX_ARM64 -> "linux-arm64"
        Platform.LINUX_X64 -> "linux-amd64"
      }
      assertTrue(recipe.url, recipe.url.contains(name))
    }
  }

  fun `test the parser reads the issues of the JSON report`() {
    val report = """
      {"Issues":[
        {"FromLinter":"errcheck","Text":"Error return value of `w.Write` is not checked","Severity":"",
         "SourceLines":["\tw.Write(nil)"],"Pos":{"Filename":"api/cmd/server/main.go","Offset":210,"Line":12,"Column":9},
         "ExpectNoLint":false,"ExpectedNoLintLinter":""},
        {"FromLinter":"staticcheck","Text":"SA4017: result not used","Severity":"error",
         "Pos":{"Filename":"lib/check/check.go","Offset":0,"Line":15,"Column":2}}
      ],"Report":{"Linters":[{"Name":"errcheck","Enabled":true}]}}
    """.trimIndent()
    val issues = GolangciLint.parse(report)
    assertEquals(2, issues.size)
    assertEquals("api/cmd/server/main.go", issues[0].file)
    assertEquals(GolangciLint.Issue("errcheck", "Error return value of `w.Write` is not checked", 12, 9, ""), issues[0].issue)
    assertEquals("error", issues[1].issue.severity)
    assertEquals(emptyList<GolangciLint.FileIssue>(), GolangciLint.parse(""))
    assertEquals(emptyList<GolangciLint.FileIssue>(), GolangciLint.parse("""{"Issues":null}"""))
  }

  /** golangci-lint 2.15.0 on testdata/go/lib (`run ./check` in the module, with testdata/go/.golangci.yml). */
  fun `test the recorded report of testdata points at the call in check go`() {
    val issues = GolangciLint.parse(resource("check.json"))
    assertEquals(1, issues.size)
    val (file, issue) = issues.single()
    assertEquals("lib/check/check.go", file)
    assertEquals(GolangciLint.Issue("staticcheck", "SA4017: ToUpper doesn't have side effects and its return value is ignored", 15, 2, ""), issue)

    val config = Path.of("../testdata/go").toAbsolutePath().normalize()
    val module = config.resolve("lib")
    val path = GolangciLint.resolve(file, module, config)
    assertEquals(module.resolve("check/check.go").toString(), path)
    val text = Files.readString(Path.of(path!!))
    val range = rangeIn(text, issue)!!
    assertEquals("strings", range.substring(text))
  }

  /** golangci-lint 2.15.0 on a line with non-ASCII text before the issue. The column 21 is a byte count. */
  fun `test the recorded report with non-ASCII text uses the byte column`() {
    val issue = GolangciLint.parse(resource("non-ascii.json")).single().issue
    assertEquals(21, issue.column)
    val text = resource("non-ascii.go.txt")
    assertEquals("strings", rangeIn(text, issue)!!.substring(text))
  }

  /** golangci-lint 2.15.0 gives a compile error as a typecheck issue at line 1. gopls shows it, thus the parser ignores it. */
  fun `test the parser ignores the recorded typecheck issue`() {
    assertEquals(emptyList<GolangciLint.FileIssue>(), GolangciLint.parse(resource("typecheck.json")))
  }

  fun `test a column after a character outside the BMP`() {
    val text = "\t\"😀\" + x\n"
    // Bytes: tab 1, quote 2, emoji 3..6, quote 7, space 8, plus 9, space 10, x 11.
    val bounds = { _: Int -> 0 to text.length - 1 }
    assertEquals(TextRange(8, 9), GolangciLintAnnotator.rangeOf(text, 1, 1, 11, bounds))
    assertEquals(TextRange(2, 4), GolangciLintAnnotator.rangeOf(text, 1, 1, 3, bounds))
  }

  private fun resource(name: String): String = javaClass.getResource("/golangci/$name")!!.readText()

  private fun rangeIn(text: String, issue: GolangciLint.Issue): TextRange? {
    val starts = listOf(0) + text.indices.filter { text[it] == '\n' }.map { it + 1 }
    return GolangciLintAnnotator.rangeOf(text, starts.size, issue.line, issue.column) { line ->
      val start = starts[line]
      start to (text.indexOf('\n', start).takeIf { it >= 0 } ?: text.length)
    }
  }

  fun `test a relative path resolves from the directory of the configuration first`() {
    val root = Files.createTempDirectory("golangci")
    val module = Files.createDirectories(root.resolve("lib"))
    Files.createDirectories(module.resolve("check"))
    val file = Files.writeString(module.resolve("check/check.go"), "package check\n")
    assertEquals(file.toString(), GolangciLint.resolve("lib/check/check.go", module, root))
    assertEquals(file.toString(), GolangciLint.resolve("check/check.go", module, root))
    assertEquals(file.toString(), GolangciLint.resolve(file.toString(), module, root))
    assertNull(GolangciLint.resolve("missing.go", module, root))
  }

  fun `test the annotation covers the identifier at the column`() {
    val text = "package a\n\tfoo_bar(x)\n"
    val bounds = { line: Int -> if (line == 0) 0 to 9 else 10 to 21 }
    assertEquals(TextRange(11, 18), GolangciLintAnnotator.rangeOf(text, 3, 2, 2, bounds))
    assertEquals(TextRange(18, 19), GolangciLintAnnotator.rangeOf(text, 3, 2, 9, bounds))
    assertEquals(TextRange(11, 21), GolangciLintAnnotator.rangeOf(text, 3, 2, 0, bounds))
    assertNull(GolangciLintAnnotator.rangeOf(text, 3, 7, 1, bounds))
    assertEquals(HighlightSeverity.WARNING, GolangciLintAnnotator.severityOf(""))
    assertEquals(HighlightSeverity.ERROR, GolangciLintAnnotator.severityOf("error"))
  }
}
