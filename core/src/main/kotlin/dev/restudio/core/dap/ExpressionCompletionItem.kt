package dev.restudio.core.dap

import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.Position

/**
 * What a completion item of a language server does in an expression of the debugger.
 *
 * The expression gets only the [name]. A snippet of the server has place holders that the expression field cannot show, so
 * [call] keeps the parentheses only. [prefix] is the text before the caret that the item replaces.
 */
data class ExpressionCompletionItem(val name: String, val prefix: String, val call: Call) {
  enum class Call { NONE, WITHOUT_ARGUMENTS, WITH_ARGUMENTS }

  companion object {
    private val NAME = Regex("""^[$@]?[\p{L}_$][\p{L}\p{N}_$]*[?!]?""")
    private val EMPTY_CALL = Regex("""^\((\$\{?0}?)?\).*""")

    /**
     * Reads [item] for the [expression] with the caret at [caret]. [start] is the place of the expression in the text of
     * the server. It returns null for an item that cannot work: one that needs a new import, or that is not a name.
     */
    fun of(item: CompletionItem, expression: String, caret: Int, start: Position): ExpressionCompletionItem? {
      if (!item.additionalTextEdits.isNullOrEmpty()) return null
      val edit = item.textEdit
      val text = edit?.map({ it.newText }, { it.newText }) ?: item.insertText ?: item.label ?: return null
      val name = NAME.find(text)?.value ?: return null
      val rest = text.substring(name.length)
      val word = wordBefore(expression, caret)
      val before = edit?.map({ it.range }, { it.insert })?.start?.let { from -> replaced(expression, caret, start, from) } ?: word
      return ExpressionCompletionItem(
        name,
        // Some servers give "name" for "$name".
        if (before.startsWith('$') && !name.startsWith('$')) before.drop(1) else before,
        when {
          !rest.startsWith("(") -> Call.NONE
          EMPTY_CALL.matches(rest) -> Call.WITHOUT_ARGUMENTS
          else -> Call.WITH_ARGUMENTS
        },
      )
    }

    /** The name before [caret], for example `To` in `rate.To`. */
    fun wordBefore(expression: String, caret: Int): String =
      expression.substring(0, caret).takeLastWhile { it.isLetterOrDigit() || it == '_' || it == '$' }

    /** The text from [from] to the caret, or null when the range starts in an other line or after the caret. */
    private fun replaced(expression: String, caret: Int, start: Position, from: Position): String? {
      val before = expression.substring(0, caret)
      val lineStart = before.lastIndexOf('\n') + 1
      val line = start.line + before.count { it == '\n' }
      if (from.line != line) return null
      val column = from.character - if (lineStart == 0) start.character else 0
      return before.substring(lineStart).takeIf { column in 0..it.length }?.substring(column)
    }
  }
}
