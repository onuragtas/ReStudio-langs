package dev.restudio.core.lsp

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.redhat.devtools.lsp4ij.client.features.LSPHoverFeature
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.MarkupKind

/**
 * Renders the hovers of library symbols that `tools/lsp-probe` recorded (cases `*-library`) with the Markdown converter
 * of LSP4IJ, as Quick Documentation shows them. The file `lsp/library-hovers.json` holds the raw `contents` values.
 *
 * Each code block must become a `<pre>` block, each link an `<a href>`, and no Markdown syntax may stay in the text.
 */
class LibraryHoverMarkdownTest : BasePlatformTestCase() {
  private val hovers: Map<String, List<JsonElement>> by lazy {
    val text = javaClass.getResource("/lsp/library-hovers.json")!!.readText()
    JsonParser.parseString(text).asJsonObject.entrySet().associate { (case, values) -> case to values.asJsonArray.toList() }
  }

  /** `contents` is a MarkupContent, or a string (a MarkedString, that is Markdown) for vtsls. */
  private fun markdown(contents: JsonElement): String =
    if (contents.isJsonPrimitive) contents.asString else contents.asJsonObject["value"].asString

  private fun render(case: String, extension: String): List<Pair<String, String>> {
    val file = myFixture.configureByText("Sample.$extension", "")
    return hovers.getValue(case).map { contents ->
      val markdown = markdown(contents)
      markdown to LSPHoverFeature().getContent(MarkupContent(MarkupKind.MARKDOWN, markdown), file)!!
    }
  }

  private fun check(case: String, extension: String) {
    val rendered = render(case, extension)
    assertFalse(case, rendered.isEmpty())
    for ((markdown, html) in rendered) {
      val message = "$case\n$markdown\n---\n$html"
      if ("```" in markdown) assertTrue(message, "<pre" in html)
      assertFalse(message, "```" in html)
      Regex("""\]\((https?://[^)]+)\)""").findAll(markdown).forEach { assertTrue(message, "href=\"${it.groupValues[1]}\"" in html) }
      assertFalse(message, "&amp;nbsp;" in html)
      assertFalse(message, "\\." in html)
    }
  }

  fun `test gopls hovers`() = check("gopls-library", "go")

  fun `test Roslyn LS hovers`() = check("roslyn-library-navigation", "cs")

  fun `test csharp-ls hovers`() = check("csharp-ls-library", "cs")

  fun `test Phpactor hovers`() = check("phpactor-library", "php")

  fun `test vtsls hovers`() = check("vtsls-library", "tsx")

  // A code block keeps the generic type: `<T>` must not become an HTML tag.
  fun `test code blocks escape generic types`() {
    val html = render("roslyn-library-navigation", "cs").first().second
    assertTrue(html, "List&lt;T&gt;" in html)
  }

  // vtsls gives `<https://…>` autolinks.
  fun `test autolinks become links`() {
    val (_, html) = render("vtsls-library", "tsx").single()
    assertTrue(html, "href=\"https://react.dev/reference/react/useState\"" in html)
  }
}
