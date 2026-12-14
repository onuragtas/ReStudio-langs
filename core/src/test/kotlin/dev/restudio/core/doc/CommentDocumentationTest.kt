package dev.restudio.core.doc

import com.intellij.codeInsight.documentation.render.DocRenderManager
import com.intellij.codeInsight.documentation.render.DocRenderPassFactory
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class CommentDocumentationTest : BasePlatformTestCase() {
  private val d = "$"

  private fun texts(fileName: String, text: String) = CommentBlocks.find(text, CommentStyle.of(fileName)!!).map { it.text }

  private fun html(fileName: String, comment: String) = CommentHtml(project, CommentStyle.of(fileName)!!).render(comment)

  private fun check(html: String, vararg parts: String) = parts.forEach { assertTrue("$it\n---\n$html", html.contains(it)) }

  fun `test finds the star comments`() {
    val source = """
      <?php
      /**
       * Pays the order.
       *
       *   indented
       * @param Order ${d}order The order.
       */
      #[Route('/pay')]
      public function pay(Order ${d}order) {
        /** @var Payment ${d}payment */
        ${d}payment = null; /** not alone */
        /**/
        /* plain */
      }
    """.trimIndent()
    assertEquals(listOf("Pays the order.\n\n  indented\n@param Order ${d}order The order."), texts("a.php", source))
    val block = CommentBlocks.find(source, CommentStyle.PHP_DOC).single()
    assertTrue(block.range.substring(source).let { it.startsWith("/**") && it.endsWith("*/") })
    assertEquals("#[Route('/pay')]", block.ownerRange!!.substring(source))
  }

  fun `test finds one line and unclosed star comments`() {
    assertEquals(listOf("The count."), texts("a.ts", "/** The count. */\nlet count = 1\n/** open"))
  }

  fun `test finds the go comments above a declaration`() {
    val source = """
      // Copyright notice.

      // Package shop sells.
      package shop

      // A loose comment.

      //go:generate stringer
      // Pay pays.
      //
      // It is safe.
      //go:noinline
      func Pay() {
      	// inner
      	return
      }
      //nolint
      var x = 1
    """.trimIndent()
    assertEquals(listOf("Package shop sells.", "Pay pays.\n\nIt is safe."), texts("a.go", source))
  }

  fun `test renders a PHPDoc`() {
    check(html("a.php", """
      Pays the order with {@see Gateway} and `cash`.

      - first
      - second
      @param array<string, int> ${d}items The *items*.
      @param ${d}plain
      @return ?Order The order & more.
      @throws \App\PayException When it fails.
      @see https://example.com/a
      @deprecated Use other.
      @method static Builder<T> query()
      @internal
    """.trimIndent()),
      "Pays the order with <code>Gateway</code> and <code>cash</code>.", "<li>first", "Params:",
      "<code>${d}items</code> <span class='grayed'>array&lt;string, int&gt;</span> – The <i>items</i>.", "<p><code>${d}plain</code></p>",
      "Returns:", "<code>?Order</code> – The order &amp; more.", "<code>\\App\\PayException</code> – When it fails.",
      "<a href=\"https://example.com/a\">", "Deprecated:", "Use other.", "@method", "static Builder&lt;T&gt; query()", "<code>@internal</code>")
  }

  fun `test renders a JSDoc`() {
    check(html("a.ts", """
      Adds. See {@link https://example.com|the site} and {@link add}.
      @param {number} [a=1] - The first.
      @param b - The second.
      @returns {Promise<{id: number}>} The sum.
      @example
      const x = {
        a: 1
      }
      @template T
    """.trimIndent()),
      "href=\"https://example.com\"", "the site", "<code>add</code>", "<code>[a=1]</code> <span class='grayed'>number</span> – The first.",
      "<code>b</code> – The second.", "<code>Promise&lt;{id: number}&gt;</code> – The sum.",
      "<pre><code>const x = {\n  a: 1\n}</code></pre>", "Type params:", "<code>T</code>")
    check(html("a.ts", "Text.\n```ts\n@Component\nclass A {}\n```\n@returns the value"), "@Component", "<p>the value")
  }

  fun `test renders a Go comment`() {
    val html = html("a.go", "Pay pays the [Order] with user_id_x.\n\n# Usage\n\nCall it:\n\n\tPay(o)\n\tcheck()\n\nRules:\n  - one\n  - two")
    check(html, "<code>Order</code>", "user_id_x", "Usage</h1>", "Pay(o)", "check()", "<li>one")
    assertTrue(html, html.contains("<pre"))
  }

  fun `test the editor gets the comments`() {
    for ((name, text) in listOf("a.php" to "<?php\n/**\n * Text.\n */\nfunction a() {}", "a.go" to "package a\n\n// Text.\nfunc A() {}", "a.vue" to "<script>\n/** Text. */\nlet a\n</script>")) {
      myFixture.configureByText(name, text)
      DocRenderManager.setDocRenderingEnabled(myFixture.editor, true)
      val items = DocRenderPassFactory.calculateItemsToRender(myFixture.editor, myFixture.file).toList()
      assertEquals(name, 1, items.size)
      assertTrue(name, items.single().textToRender!!.contains("Text."))
    }
  }
}
