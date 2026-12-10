package dev.restudio.core.lsp

import com.intellij.openapi.util.TextRange
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.usages.impl.rules.UsageType
import com.redhat.devtools.lsp4ij.usages.LSPUsagePsiElement
import org.eclipse.lsp4j.DocumentHighlightKind

/**
 * Checks the read and write groups of Find Usages. The highlights are the gopls v0.24 result that `tools/lsp-probe`
 * recorded (case `gopls-library`, variable `count` in `testdata/go-deps/mod/main.go`).
 */
class ReadWriteUsageTypeProviderTest : BasePlatformTestCase() {
  private val text = """
    package main

    func main() {
    	count := 2
    	count = count + 1
    	println(count)
    }
  """.trimIndent()

  /** The gopls kinds: `Write` for `count := 2` and `count = …`, `Read` for the other uses. */
  private fun goplsHighlights(): List<Pair<TextRange, DocumentHighlightKind>> {
    val kinds = listOf(DocumentHighlightKind.Write, DocumentHighlightKind.Write, DocumentHighlightKind.Read, DocumentHighlightKind.Read)
    return occurrences().zip(kinds)
  }

  private fun occurrences(): List<TextRange> =
    Regex("count").findAll(text).map { TextRange(it.range.first, it.range.last + 1) }.toList()

  fun `test the kinds of a file come from one request`() {
    val file = myFixture.configureByText("main.go", text)
    var requests = 0
    val load = { _: Int -> requests++; goplsHighlights() }
    val kinds = occurrences().map { HighlightKinds.kindOf(file, it, load) }
    assertEquals(
      listOf(DocumentHighlightKind.Write, DocumentHighlightKind.Write, DocumentHighlightKind.Read, DocumentHighlightKind.Read),
      kinds,
    )
    assertEquals(1, requests)
  }

  fun `test a change of the file loads the kinds again`() {
    val file = myFixture.configureByText("main.go", text)
    var requests = 0
    val load = { _: Int -> requests++; goplsHighlights() }
    HighlightKinds.kindOf(file, occurrences()[0], load)
    myFixture.type(" ")
    HighlightKinds.kindOf(file, occurrences()[0], load)
    assertEquals(2, requests)
  }

  fun `test a range without a highlight is text and loads one time`() {
    val file = myFixture.configureByText("main.go", text)
    var requests = 0
    val load = { _: Int -> requests++; emptyList<Pair<TextRange, DocumentHighlightKind>>() }
    val main = TextRange(text.indexOf("main()"), text.indexOf("main()") + 4)
    assertEquals(DocumentHighlightKind.Text, HighlightKinds.kindOf(file, main, load))
    assertEquals(DocumentHighlightKind.Text, HighlightKinds.kindOf(file, main, load))
    assertEquals(1, requests)
  }

  fun `test no answer of the server gives no kind`() {
    val file = myFixture.configureByText("main.go", text)
    assertNull(HighlightKinds.kindOf(file, occurrences()[0]) { null })
  }

  fun `test the kinds map to the read and write usage types`() {
    assertEquals(UsageType.WRITE, ReadWriteUsageTypeProvider.usageType(DocumentHighlightKind.Write))
    assertEquals(UsageType.READ, ReadWriteUsageTypeProvider.usageType(DocumentHighlightKind.Read))
    assertNull(ReadWriteUsageTypeProvider.usageType(DocumentHighlightKind.Text))
    assertNull(ReadWriteUsageTypeProvider.usageType(null))
  }

  fun `test only the references of LSP4IJ get a type`() {
    val file = myFixture.configureByText("main.go", text)
    val provider = ReadWriteUsageTypeProvider()
    assertNull(provider.getUsageType(file))
    val definition = LSPUsagePsiElement(file, occurrences()[0]).apply { kind = LSPUsagePsiElement.UsageKind.definitions }
    assertNull(provider.getUsageType(definition))
  }

  fun `test the provider comes before the provider of LSP4IJ`() {
    val providers = com.intellij.usages.impl.rules.UsageTypeProvider.EP_NAME.extensionList.map { it.javaClass.simpleName }
    assertTrue(providers.toString(), providers.indexOf("ReadWriteUsageTypeProvider") < providers.indexOf("LSPUsageTypeProvider"))
  }
}
