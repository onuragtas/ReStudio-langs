package dev.restudio.uitest

import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.ui.components.elements.JTreeUiComponent
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.waitForProjectOpen
import dev.restudio.data.ui.UiTestIde
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The functions around the editor: the settings, the status bar, the new projects, and the test and script runners. */
class WorkspaceUiTest {
  @Test
  fun goAndWeb() {
    val project = UiTestIde.newProject("workspace").writeFiles(mapOf(
      "go.mod" to "module example.com/shop\n\ngo 1.24",
      "main.go" to "package main\n\nimport \"example.com/shop/price\"\n\nfunc main() {\n\tprintln(price.Total(1))\n}",
      "price/price.go" to "// Package price has the prices.\npackage price\n\n// Total adds the tax.\nfunc Total(value int) int {\n\treturn value + 1\n}",
      "price/price_test.go" to "package price\n\nimport \"testing\"\n\nfunc TestTotal(t *testing.T) {\n\tif Total(1) != 2 {\n\t\tt.Fatal(\"wrong\")\n\t}\n}\n\nfunc TestWrong(t *testing.T) {\n\tt.Fatal(\"this test fails\")\n}",
      "package.json" to "{\n  \"name\": \"shop\",\n  \"private\": true,\n  \"scripts\": {\n    \"hello\": \"node -e \\\"console.log('hello from npm')\\\"\"\n  }\n}",
    ))
    UiTestIde.run("workspace", project) {
      waitForProjectOpen(3.minutes)
      checks("workspace") {
        check("the Go server reads the module") { waitForServer("main.go", "price.Total", "Total", Place("price.go", 5)) }
        check("the status bar shows the language server") {
          waitForText("//div[contains(@class, 'StatusBar')]", "LSP 1/1")
        }
        check("the names of a new Go package are known") {
          val editor = open("main.go")
          val original = editor.text
          editor.text = original.replace("import \"example.com/shop/price\"", "import (\n\t\"example.com/shop/price\"\n\t\"example.com/shop/tools\"\n)").replace("price.Total(1)", "price.Total(tools.Size())")
          waitFor("The package is not known", 60.seconds, getter = { problems(editor) }) { it.isNotEmpty() }
          project.writeFiles(mapOf("tools/tools.go" to "// Package tools has the tools.\npackage tools\n\n// Size gives the size.\nfunc Size() int {\n\treturn 1\n}"))
          readFilesAgain()
          waitFor("The file has no problem", 60.seconds, getter = { problems(editor) }) { it.isEmpty() }
          editor.text = original
        }
        check("a Go test that passes") {
          val line = open("price/price_test.go").getLineNumber("func TestTotal")
          clickRunIcon(line, "Run")
          waitForText(TOOL_WINDOW, "1 test passed", timeout = 2.minutes)
        }
        check("a Go test that fails") {
          val line = open("price/price_test.go").getLineNumber("func TestWrong")
          clickRunIcon(line, "Run")
          waitForText(TOOL_WINDOW, "1 test failed", "this test fails", timeout = 2.minutes)
        }
        check("an npm script runs from its icon") {
          val line = open("package.json").getLineNumber("\"hello\"")
          clickRunIcon(line, "Run")
          waitFor("The console has the output", 60.seconds, getter = { consoleText() }) { "hello from npm" in it }
        }
        check("rename shows the changes of both files first") {
          val editor = open("price/price.go")
          editor.moveCaretToOffset(editor.offsetOf("func Total", "Total") + 2)
          rename(editor, "Sum")
          waitForText(TOOL_WINDOW, "Changes to rename to 'Sum'")
          applyRename()
          waitFor("The other file has the new name", 30.seconds) { "price.Sum(1)" in open("main.go").text }
        }
        check("the settings show the tools") {
          invokeAction("ShowSettings", now = false)
          val tree = ui.x("$DIALOG//div[@class='MyTree']", JTreeUiComponent::class.java)
          try {
            waitFor("The settings open", 60.seconds) { tree.present() }
            tree.clickPath("ReStudio", "Tools", fullMatch = true)
            waitForText(DIALOG, "Found:")
            // The page scrolls, so these look at the labels and not at the painted text.
            for (tool in listOf("gopls", "Delve", "Roslyn LS", "vtsls", "vscode-php-debug", "netcoredbg")) {
              waitFor("The page has $tool", 10.seconds) { ui.xx("$DIALOG//div[contains(@text, '$tool')]").list().isNotEmpty() }
            }
            for ((page, text) in mapOf("Data AI" to "Start the MCP server", ".NET" to "", "Go" to "", "PHP" to "", "Web" to "")) {
              tree.clickPath("ReStudio", page, fullMatch = true)
              if (text.isNotEmpty()) waitFor("The page $page has '$text'", 30.seconds) { ui.xx("$DIALOG//div[contains(@visible_text, '$text')]").list().isNotEmpty() }
            }
            paintWindows("workspace-settings")
          }
          finally {
            // The window is not modal, so it would stay over the next checks.
            clickDialogButton("Cancel")
            waitFor("The settings close", 30.seconds) { !tree.present() }
          }
        }
        check("the new project dialog has the languages") {
          invokeAction("NewProject", now = false)
          waitForText(DIALOG, "Go", ".NET", "PHP", "JavaScript / TypeScript", timeout = 60.seconds)
          paintWindows("workspace-new-project")
          clickDialogButton("Cancel")
          waitFor("The dialog closes", 30.seconds) { ui.xx(DIALOG).list().isEmpty() }
        }
        paintWindows("workspace")
      }
    }
  }

  private companion object {
    const val TOOL_WINDOW = "//div[@class='InternalDecoratorImpl']"
  }
}
