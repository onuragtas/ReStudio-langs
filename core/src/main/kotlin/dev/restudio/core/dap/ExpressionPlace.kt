package dev.restudio.core.dap

/**
 * The place in a source file where an expression of the debugger can stand, so that a language server sees it in the
 * scope of the line where the program stands.
 *
 * [offset] is the place in the text. [after] is the text that goes after the expression, so that the code after it stays
 * readable for the parser of the server.
 */
data class ExpressionPlace(val offset: Int, val after: String) {
  companion object {
    private const val AFTER_STATEMENT = ";\n"
    private const val AFTER_OPERAND = " + "

    /** A statement never has more lines than this before the line of the debugger. */
    private const val MAX_LINES_UP = 40

    /** The header of a function. Delve stops at it, but the parameters exist only after the brace. */
    private val FUNCTION_HEADER = Regex("""\b(func|function)\b.*\{\s*$""")

    /** A line that starts or ends like this is a part of a longer statement. */
    private val CONTINUES_PREVIOUS = listOf(".", "?", ":", "&&", "||", "+", ")", "]", "->", "=>")
    private val CONTINUES_IN_NEXT = listOf("(", "[", ",", "=", "+", "&&", "||", "?")

    /** Returns the place for the line [line] (from 0) of [text]. */
    fun find(text: CharSequence, line: Int): ExpressionPlace {
      val lines = Lines(text)
      var current = line.coerceIn(0, lines.count - 1)
      val first = lines[current]
      if (first.trimStart().startsWith("{")) return ExpressionPlace(lines.start(current) + first.indexOf('{') + 1, AFTER_STATEMENT)
      if (FUNCTION_HEADER.containsMatchIn(first)) return ExpressionPlace(lines.start(current) + first.lastIndexOf('{') + 1, AFTER_STATEMENT)
      repeat(MAX_LINES_UP) {
        val code = lines[current]
        bodyAfterArrow(code)?.let { return ExpressionPlace(lines.start(current) + it, AFTER_OPERAND) }
        val previous = (current - 1 downTo 0).firstOrNull { lines[it].isNotBlank() }
        val before = previous?.let { lines[it].trimEnd() }.orEmpty()
        if (before.endsWith("=>")) return ExpressionPlace(lines.start(current) + indent(code), AFTER_OPERAND)
        val inside = CONTINUES_PREVIOUS.any { code.trimStart().startsWith(it) } || CONTINUES_IN_NEXT.any { before.endsWith(it) }
        if (previous == null || !inside) return ExpressionPlace(lines.start(current) + indent(code), AFTER_STATEMENT)
        current = previous
      }
      return ExpressionPlace(lines.start(line) + indent(lines[line]), AFTER_STATEMENT)
    }

    /**
     * Returns the start of the body in a line such as `decimal Tax(decimal rate) => Price * rate;`, or null.
     * An arrow in the arguments of a call or after an assignment is a lambda. The place before its statement is better.
     */
    private fun bodyAfterArrow(code: String): Int? {
      val arrow = code.indexOf("=>")
      if (arrow < 0) return null
      val head = code.substring(0, arrow)
      if (head.count { it == '(' } != head.count { it == ')' } || Regex("""[^=!<>]=[^=]""").containsMatchIn(head)) return null
      val body = (arrow + 2 until code.length).firstOrNull { !code[it].isWhitespace() } ?: return null
      return body.takeIf { code[it] != '{' }
    }

    private fun indent(code: String): Int = code.length - code.trimStart().length
  }

  private class Lines(private val text: CharSequence) {
    private val starts = buildList {
      add(0)
      text.forEachIndexed { i, c -> if (c == '\n') add(i + 1) }
    }
    val count: Int get() = starts.size

    fun start(line: Int): Int = starts[line]

    operator fun get(line: Int): String =
      text.substring(starts[line], if (line + 1 < count) starts[line + 1] - 1 else text.length).removeSuffix("\r")
  }
}
