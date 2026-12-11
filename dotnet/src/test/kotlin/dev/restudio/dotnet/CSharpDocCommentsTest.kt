package dev.restudio.dotnet

import com.intellij.codeInsight.documentation.render.DocRenderManager
import com.intellij.codeInsight.documentation.render.DocRenderPassFactory
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.dotnet.doc.CSharpDocComments

/** A C# file has no PSI, so the `///` comments come from the file text. */
class CSharpDocCommentsTest : BasePlatformTestCase() {
  private val source = """
    namespace Shop;

    /// <summary>Handles the success callback.</summary>
    /// <remarks>
    /// <b>Differences from shopping-loan:</b>
    /// <list type="bullet">
    /// <item><c>bank_code</c> comes from <c>${'$'}order-&gt;getKkBankCode()</c>, see
    /// <see cref="Payment.Checkout.Application.Contracts.Repositories.Models.OrderCallbackDetail.KkBankCode"/>.</item>
    /// <item><term>gate</term><description>The webhook value, else <c>kk_gate</c> &amp; more.</description></item>
    /// </list>
    /// </remarks>
    /// <param name="order">The order.</param>
    /// <returns>The HTML page. See <see langword="null"/>.</returns>
    [HttpPost]
    public string Success(Order order) => "";

    //// Not a doc comment.
    // A plain comment.
    public int Count { get; }
  """.trimIndent()

  fun `test finds each doc block and its owner`() {
    val blocks = CSharpDocComments.blocks(source)
    assertEquals(1, blocks.size)
    val block = blocks.single()
    assertTrue(block.range.substring(source).startsWith("/// <summary>"))
    assertTrue(block.range.substring(source).endsWith("</returns>"))
    assertEquals("public string Success(Order order) => \"\";", block.ownerRange!!.substring(source))
    assertTrue(block.xml.startsWith("<summary>Handles"))
  }

  fun `test renders the summary, the list and the sections`() {
    val html = CSharpDocComments.render(CSharpDocComments.blocks(source).single().xml)
    assertTrue(html, html.contains("<p>Handles the success callback.</p>"))
    assertTrue(html, html.contains("<ul><li><code>bank_code</code> comes from <code>${'$'}order-&gt;getKkBankCode()</code>, see " +
                                   "<code>OrderCallbackDetail.KkBankCode</code>.</li>"))
    assertTrue(html, html.contains("<li><b>gate</b> – The webhook value, else <code>kk_gate</code> &amp; more.</li></ul>"))
    assertTrue(html, html.contains("Params:"))
    assertTrue(html, html.contains("<p><code>order</code> – The order.</p>"))
    assertTrue(html, html.contains("Returns:"))
    assertTrue(html, html.contains("See <code>null</code>."))
  }

  fun `test keeps generic types and a loose ampersand as text`() {
    val html = CSharpDocComments.render("<summary>Returns Task<bool> when a && b.</summary>")
    assertTrue(html, html.contains("<p>Returns Task&lt;bool&gt; when a &amp;&amp; b.</p>"))
  }

  fun `test shows the text when the xml is broken`() {
    val html = CSharpDocComments.render("<summary>Open <c>tag")
    assertTrue(html, html.contains("<p>Open tag</p>"))
  }

  fun `test keeps the code block lines`() {
    val html = CSharpDocComments.render("<example><code>\n  var a = 1;\n  var b = 2;\n</code></example>")
    assertTrue(html, html.contains("<pre><code>var a = 1;\nvar b = 2;</code></pre>"))
  }

  fun `test shortens a cref`() {
    assertEquals("List<T>", CSharpDocComments.crefText("T:List{T}"))
    assertEquals("Dictionary<string, int>.Add()", CSharpDocComments.crefText("M:System.Collections.Generic.Dictionary{string, int}.Add(string, int)"))
    assertEquals("PaymentCallbackResultPage.Render", CSharpDocComments.crefText("PaymentCallbackResultPage.Render"))
  }

  fun `test the editor renders the doc comment`() {
    myFixture.configureByText("Callback.cs", source)
    DocRenderManager.setDocRenderingEnabled(myFixture.editor, true)
    val items = DocRenderPassFactory.calculateItemsToRender(myFixture.editor, myFixture.file).toList()
    assertEquals(1, items.size)
    val text = items.single().textToRender!!
    assertTrue(text, text.contains("OrderCallbackDetail.KkBankCode"))
    assertTrue(text, text.contains("class=\"sections\"") || text.contains("class='sections'"))
  }

  fun `test a file that is not C# has no doc items`() {
    myFixture.configureByText("notes.txt", source)
    DocRenderManager.setDocRenderingEnabled(myFixture.editor, true)
    assertTrue(DocRenderPassFactory.calculateItemsToRender(myFixture.editor, myFixture.file).isEmpty)
  }
}
