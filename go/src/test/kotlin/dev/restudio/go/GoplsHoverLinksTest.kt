package dev.restudio.go

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.go.lsp.GoplsHoverFeature
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.MarkupKind

/**
 * The hover of `http.HandleFunc` that gopls v0.24 gave to `tools/lsp-probe` (case `gopls-library-workspace`). Its links
 * go to declarations in GOROOT as `#line,column`, both from 1.
 */
class GoplsHoverLinksTest : BasePlatformTestCase() {
  private val server = "file:///opt/homebrew/Cellar/go/1.27.3/libexec/src/net/http/server.go"
  private val hover = "```go\nfunc http.HandleFunc(pattern string, handler func(http.ResponseWriter, *http.Request))\n```\n\n---\n\n" +
    "HandleFunc registers the handler function for the given pattern in [DefaultServeMux]($server#2660,5). " +
    "The documentation for [ServeMux]($server#2647,6) explains how patterns are matched.\n\n\n---\n\n" +
    "[`http.HandleFunc` on pkg.go.dev](https://pkg.go.dev/net/http#HandleFunc)"

  fun `test the links get the position format of LSP4IJ`() {
    val markdown = GoplsHoverFeature.rewriteLinks(hover)
    // `var DefaultServeMux` is on line 2660; the name starts at character 4.
    assertTrue(markdown, "[DefaultServeMux]($server#L2660:4)" in markdown)
    assertTrue(markdown, "[ServeMux]($server#L2647:5)" in markdown)
    assertTrue(markdown, "(https://pkg.go.dev/net/http#HandleFunc)" in markdown)
  }

  fun `test Quick Documentation shows the changed links`() {
    val file = myFixture.configureByText("main.go", "package main\n")
    val html = GoplsHoverFeature().getContent(MarkupContent(MarkupKind.MARKDOWN, hover), file)!!
    assertTrue(html, "href=\"$server#L2660:4\"" in html)
    assertTrue(html, "href=\"https://pkg.go.dev/net/http#HandleFunc\"" in html)
  }

  fun `test text without file links does not change`() {
    val text = "see [x](https://example.com/a#1,2) and `a#1,2`"
    assertEquals(text, GoplsHoverFeature.rewriteLinks(text))
  }
}
