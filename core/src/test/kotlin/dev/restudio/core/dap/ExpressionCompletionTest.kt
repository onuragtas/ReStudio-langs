package dev.restudio.core.dap

import dev.restudio.core.dap.ExpressionCompletionItem.Call
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.InsertTextFormat
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpressionCompletionTest {
  /** Puts `X` at the place for the line that has `<` at its end, and checks the text. */
  private fun check(source: String, expected: String) {
    val line = source.lines().indexOfFirst { it.endsWith("<") }
    val text = source.replace("<\n", "\n").removeSuffix("<")
    val place = ExpressionPlace.find(text, line)
    assertEquals(expected, StringBuilder(text).insert(place.offset, "X" + place.after).toString())
  }

  @Test
  fun `an expression goes before the statement`() =
    check("{\n  var a = 1;\n  var b = list.Sum(p => p.Tax(a));<\n}", "{\n  var a = 1;\n  X;\nvar b = list.Sum(p => p.Tax(a));\n}")

  @Test
  fun `an expression goes after the brace of a function`() {
    check("func Hello(name string) string {<\n\treturn name\n}", "func Hello(name string) string {X;\n\n\treturn name\n}")
    check("bool Check(int a)\n{<\n  return a > 0;\n}", "bool Check(int a)\n{X;\n\n  return a > 0;\n}")
  }

  @Test
  fun `an expression goes into the body of a member without braces`() {
    check("  decimal Tax(decimal rate) => Price * rate;<", "  decimal Tax(decimal rate) => X + Price * rate;")
    check("  bool IsMember(string id) =>\n    long.TryParse(id, out var n) && n > 0;<", "  bool IsMember(string id) =>\n    X + long.TryParse(id, out var n) && n > 0;")
  }

  @Test
  fun `an expression goes before the first line of a long statement`() =
    check("  var a = items\n    .Where(x => x > 1)\n    .ToList();<", "  X;\nvar a = items\n    .Where(x => x > 1)\n    .ToList();")

  @Test
  fun `a snippet keeps only the name and the parentheses`() {
    val start = Position(10, 4)
    fun item(text: String, from: Int) = CompletionItem("label").apply {
      insertTextFormat = InsertTextFormat.Snippet
      textEdit = Either.forLeft(TextEdit(Range(Position(10, from), Position(10, from)), text))
    }
    assertEquals(ExpressionCompletionItem("Append", "", Call.WITH_ARGUMENTS), ExpressionCompletionItem.of(item("Append(\${1:})", 8), "fmt.", 4, start))
    assertEquals(ExpressionCompletionItem("Upper", "Up", Call.WITHOUT_ARGUMENTS), ExpressionCompletionItem.of(item("Upper()", 9), "item.Up", 7, start))
    assertEquals(ExpressionCompletionItem("rate", "ra", Call.NONE), ExpressionCompletionItem.of(item("rate", 4), "ra", 2, start))
  }

  @Test
  fun `a php name keeps its dollar`() {
    assertEquals(ExpressionCompletionItem("\$prices", "\$pr", Call.NONE), ExpressionCompletionItem.of(CompletionItem("\$prices"), "\$pr", 3, Position(0, 0)))
    assertEquals(ExpressionCompletionItem("prices", "pr", Call.NONE), ExpressionCompletionItem.of(CompletionItem("prices"), "\$pr", 3, Position(0, 0)))
  }

  @Test
  fun `an item with a new import is not for an expression`() {
    val item = CompletionItem("Sprintf").apply { additionalTextEdits = listOf(TextEdit(Range(Position(0, 0), Position(0, 0)), "import \"fmt\"")) }
    assertNull(ExpressionCompletionItem.of(item, "Spr", 3, Position(0, 0)))
  }

  @Test
  fun `the debugger evaluates only a receiver without a call`() {
    assertEquals("order.Customer", FrameValues.receiver("order.Customer."))
    assertEquals("\$this->order", FrameValues.receiver("1 + \$this->order->"))
    assertNull(FrameValues.receiver("load().Customer."))
    assertNull(FrameValues.receiver("items[0].Name."))
    assertNull(FrameValues.receiver("load()."))
  }

  @Test
  fun `the member operators open the list`() {
    for (text in listOf("rate.", "rate?.", "\$a->", "Foo::")) assertTrue(text, FrameCompletionContributor.isMemberAccess(text, text.length))
    for (text in listOf("rate", "a > ", "a ? b :")) assertFalse(text, FrameCompletionContributor.isMemberAccess(text, text.length))
  }
}
