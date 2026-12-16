package dev.restudio.php.debug

import dev.restudio.core.dap.ExpressionClient
import dev.restudio.core.dap.ExpressionEvaluation
import dev.restudio.php.PhpBundle
import org.eclipse.lsp4j.debug.EvaluateArgumentsContext
import org.eclipse.lsp4j.debug.EvaluateResponse
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletableFuture.completedFuture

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

  override fun evaluateInCaller(client: ExpressionClient, expression: String, frameId: Int, context: String): CompletableFuture<EvaluateResponse> =
    PhpCallerExpression { client.ask(it, frameId, EvaluateArgumentsContext.HOVER) }.evaluate(expression) { client.ask(prepare(it), frameId, context) }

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

/**
 * Evaluates an expression in the frame of a caller. Xdebug runs code only in the top frame. There, the same names are other
 * variables or none, and the result was wrong without an error. But Xdebug can read a variable of each frame. So this puts the
 * values into the expression.
 *
 * [read] reads a variable, an element or a property in the frame.
 */
internal class PhpCallerExpression(private val read: (String) -> CompletableFuture<EvaluateResponse>) {
  fun evaluate(expression: String, run: (String) -> CompletableFuture<EvaluateResponse>): CompletableFuture<EvaluateResponse> {
    val text = expression.trim()
    if (PLACE.matches(text)) return read(text)
    // First the variables in an index, because they are a part of the place of an other value.
    return replace(text, INDEX) { "[$it]" }.thenCompose { replace(it, TOKEN) { value -> value } }.thenCompose(run)
  }

  private fun replace(text: String, pattern: Regex, shown: (String) -> String): CompletableFuture<String> {
    val parts = mutableListOf<CompletableFuture<String>>()
    var end = 0
    for (match in pattern.findAll(text)) {
      parts += completedFuture(text.substring(end, match.range.first))
      end = match.range.last + 1
      val place = match.groups[1]?.value
      parts += when {
        place != null -> literal(place).thenApply(shown)
        match.value.startsWith('"') && '$' in match.value -> CompletableFuture.failedFuture(unsupported(match.value))
        else -> completedFuture(match.value)
      }
    }
    parts += completedFuture(text.substring(end))
    return parts.fold(completedFuture("")) { all, part -> all.thenCombine(part, String::plus) }
  }

  private fun literal(place: String): CompletableFuture<String> =
    read(place).thenCompose { value ->
      val text = value.result
      when {
        // php-debug gives this text, and no error.
        text == "no result" -> CompletableFuture.failedFuture(ExpressionClient.error(PhpBundle.message("evaluate.caller.missing", place)))
        text.length > 1 && text.startsWith('"') -> completedFuture(quote(text.removeSurrounding("\"")))
        text.toDoubleOrNull() != null || text in CONSTANTS -> completedFuture("($text)")
        else -> CompletableFuture.failedFuture(unsupported(place))
      }
    }

  private fun quote(text: String) = "'" + text.replace("\\", "\\\\").replace("'", "\\'") + "'"

  private fun unsupported(place: String) = ExpressionClient.error(PhpBundle.message("evaluate.caller.unsupported", place))

  private companion object {
    val CONSTANTS = setOf("true", "false", "null")
    const val KEY = """\[(?:'(?:\\.|[^'\\])*'|"[^"$\\]*"|\(?-?\d+\)?)]"""
    const val NAME = """\$\w+(?:\??->\w+(?!\s*\(|\w)|$KEY)*"""
    val PLACE = Regex(NAME)
    val INDEX = Regex("""\[\s*(\$\w+)\s*]""")
    val TOKEN = Regex("""'(?:\\.|[^'\\])*'|"(?:\\.|[^"\\])*"|($NAME)""")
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
