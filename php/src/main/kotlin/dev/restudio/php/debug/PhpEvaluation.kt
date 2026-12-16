package dev.restudio.php.debug

import dev.restudio.core.dap.ExpressionEvaluation
import java.util.Base64

/**
 * Evaluates statements, not only an expression.
 *
 * Xdebug runs `return <expression>;`. So it stops after the first of two statements, and `function` or `foreach` is a syntax
 * error. This runs such a text with `eval`, which uses the variables of the frame, and returns the value of the last statement.
 */
object PhpEvaluation : ExpressionEvaluation {
  override fun prepare(expression: String): String {
    val statements = PhpStatements.split(expression)
    val last = statements.lastOrNull() ?: return expression
    if (statements.size == 1 && !PhpStatements.isStatement(last)) return expression
    val code = statements.dropLast(1).joinToString("\n") + "\n" + if (PhpStatements.isStatement(last)) last else "return $last"
    // Base64 needs no quotes, and the text can have all characters.
    return "eval(base64_decode('${Base64.getEncoder().encodeToString(uniqueNames(code, statements).toByteArray())}'))"
  }

  /**
   * Gives each new function and class an own name. A second declaration of a name is a fatal error in PHP, and it would end the
   * request when the user evaluates the same text again.
   */
  private fun uniqueNames(code: String, statements: List<String>): String {
    val suffix = "__" + System.nanoTime().toString(36)
    return statements.mapNotNull { PhpStatements.declaredName(it) }.distinct().fold(code) { text, name ->
      Regex("""(?<![\w$\\>:])${Regex.escape(name)}(?!\w)""").replace(text, name + suffix)
    }
  }
}

internal object PhpStatements {
  private val DECLARATION = Regex("""^(?:function\s+&?\s*|(?:(?:abstract|final|readonly)\s+)*class\s+|interface\s+|trait\s+|enum\s+)(\w+)""", RegexOption.IGNORE_CASE)
  private val BLOCK = Regex("""^(?:if|for|foreach|while|do|switch|try|declare)\b""", RegexOption.IGNORE_CASE)
  private val COMMAND = Regex("""^(?:echo|return|unset|global|static\s+\$|const|break|continue|goto|use|namespace)(?!\w)""", RegexOption.IGNORE_CASE)
  private val CONTINUED = Regex("""^\s*(?:else|elseif|catch|finally|while)\b""", RegexOption.IGNORE_CASE)
  private val TOKEN = Regex("""'(?:\\.|[^'\\])*'|"(?:\\.|[^"\\])*"|/\*.*?\*/|//[^\n]*|#(?!\[)[^\n]*|<<<\s*(["']?)(\w+)\1\n.*?\n\s*\2\b|[(\[{]|[)\]}]|;""", RegexOption.DOT_MATCHES_ALL)

  /** True when [text] is not an expression, so it has no value. */
  fun isStatement(text: String): Boolean = isBlock(text) || COMMAND.containsMatchIn(text)

  /** The name of the function or the class that [text] declares. */
  fun declaredName(text: String): String? = DECLARATION.find(text)?.groupValues?.get(1)

  private fun isBlock(text: String) = DECLARATION.containsMatchIn(text) || BLOCK.containsMatchIn(text)

  /** Splits [code] into its statements. Each one has its `;` or its `}` at the end. */
  fun split(code: String): List<String> {
    val statements = mutableListOf<String>()
    var start = 0
    var depth = 0
    fun add(end: Int) {
      val statement = code.substring(start, end).trim()
      if (statement.isNotEmpty() && statement != ";") statements += if (statement.endsWith(';') || isBlock(statement)) statement else "$statement;"
      start = end
    }
    for (token in TOKEN.findAll(code)) {
      when (token.value) {
        "(", "[", "{" -> depth++
        ")", "]", "}" -> {
          depth--
          val text = code.substring(start, token.range.last + 1).trim()
          if (depth == 0 && token.value == "}" && isBlock(text) && !isContinued(text, code.substring(token.range.last + 1))) add(token.range.last + 1)
        }
        ";" -> if (depth == 0) add(token.range.last + 1)
      }
    }
    add(code.length)
    return statements
  }

  private fun isContinued(text: String, next: String): Boolean {
    val word = CONTINUED.find(next)?.value?.trim()?.lowercase() ?: return false
    return word != "while" || text.startsWith("do", ignoreCase = true)
  }
}
