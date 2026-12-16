package dev.restudio.go.debug

import dev.restudio.core.dap.ExpressionClient
import dev.restudio.core.dap.ExpressionClient.Companion.recover
import dev.restudio.core.dap.ExpressionEvaluation
import dev.restudio.go.GoBundle
import org.eclipse.lsp4j.debug.EvaluateArgumentsContext
import org.eclipse.lsp4j.debug.EvaluateResponse
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletableFuture.completedFuture

/**
 * Calls the functions in an expression, and gives variables new values.
 *
 * Delve does the two only when the expression starts with `call`, so that nothing changes by accident. A user of the
 * Evaluate window who writes a call or an assignment wants it, and does not know this word.
 */
object DelveEvaluation : ExpressionEvaluation {
  private const val CALL = "call "
  private const val NEEDS_CALL = "without using 'call'"

  /** Delve reads one Go expression. So `=`, `+=`, `++` are syntax errors for it. */
  private val SYNTAX_ERROR = Regex("""expected ('==', found '='|'EOF', found)""")
  private val BYTES = Regex("""\[](byte|rune|uint8|int32)\s*\(""")
  private val LITERAL_TYPE = Regex("""u?int(8|16|32|64|ptr)?|float(32|64)|bool""")
  private val PANIC = Regex("""\bpanic\s*\(""")

  override fun retry(client: ExpressionClient, expression: String, frameId: Int?, context: String, error: ResponseErrorException): CompletableFuture<EvaluateResponse> {
    val message = error.responseError.message
    val assignment = if (SYNTAX_ERROR.containsMatchIn(message)) GoAssignment.parse(expression) else null
    val answer = when {
      NEEDS_CALL in message -> call(client, expression, frameId, context)
      assignment != null -> assign(client, assignment, frameId, context)
      else -> CompletableFuture.failedFuture(error)
    }
    return answer.recover { CompletableFuture.failedFuture(explain(it, expression)) }
  }

  /** Delve tells a limit in the words of its own code. */
  private fun explain(error: ResponseErrorException, expression: String): ResponseErrorException {
    val message = error.responseError.message
    return when {
      "FuncLit not implemented" in message -> ExpressionClient.error(GoBundle.message("evaluate.function.refused"))
      "symbol value for panic" in message && PANIC.containsMatchIn(expression) -> ExpressionClient.error(GoBundle.message("evaluate.panic.refused"))
      else -> error
    }
  }

  private fun assign(client: ExpressionClient, assignment: GoAssignment, frameId: Int?, context: String): CompletableFuture<EvaluateResponse> {
    val (target, value) = assignment
    return client.ask(target, frameId, context).thenCompose { old ->
      when {
        isText(old) -> evaluate(client, value, frameId).thenCompose { new ->
          client.ask("$CALL$target = ${if (isText(new)) new.result else value}", frameId, context)
        }
        else -> call(client, value, frameId, context, "$target = ")
      }
    }.thenCompose { client.ask(target, frameId, context) }
  }

  private fun call(client: ExpressionClient, expression: String, frameId: Int?, context: String, target: String = ""): CompletableFuture<EvaluateResponse> =
    if (BYTES.containsMatchIn(expression)) refuse("evaluate.bytes.refused")
    else withLiterals(client, expression, frameId).thenCompose { client.ask(CALL + target + it, frameId, context) }

  /**
   * Puts the values of the calculated texts into [expression].
   *
   * Delve keeps a calculated text in its own memory, and a function or a variable then gets a broken pointer. For a literal,
   * Delve takes memory in the program.
   */
  private fun withLiterals(client: ExpressionClient, expression: String, frameId: Int?): CompletableFuture<String> =
    GoArguments.find(expression).asReversed().fold(completedFuture(expression)) { known, range ->
      known.thenCompose { text ->
        val argument = expression.substring(range)
        val value = if (GoArguments.isCalculated(argument)) {
          evaluate(client, argument, frameId).thenApply { if (isText(it) || LITERAL_TYPE.matches(it.type.orEmpty())) it.result else argument }
        }
        else withLiterals(client, argument, frameId)
        value.thenApply { text.replaceRange(range, it) }
      }
    }

  /** The context "clipboard" gives the full text as a Go literal. */
  private fun evaluate(client: ExpressionClient, value: String, frameId: Int?): CompletableFuture<EvaluateResponse> =
    client.ask(value, frameId, EvaluateArgumentsContext.CLIPBOARD).recover {
      if (NEEDS_CALL in it.responseError.message) call(client, value, frameId, EvaluateArgumentsContext.CLIPBOARD) else CompletableFuture.failedFuture(it)
    }.thenCompose { if (isText(it) && (it.result.length == 1 || !it.result.endsWith('"'))) refuse("evaluate.text.cut") else completedFuture(it) }

  private fun isText(response: EvaluateResponse) = response.type == "string" || response.result.orEmpty().startsWith('"')

  private fun refuse(key: String): CompletableFuture<EvaluateResponse> = CompletableFuture.failedFuture(ExpressionClient.error(GoBundle.message(key)))
}

/** The statement `target = value`. The other forms, for example `target += 1` and `target++`, get the same form. */
internal data class GoAssignment(val target: String, val value: String) {
  companion object {
    private val OPERATORS = listOf("&^", "<<", ">>", "+", "-", "*", "/", "%", "&", "|", "^")

    /** Returns `null` when [text] is not one assignment to one variable. */
    fun parse(text: String): GoAssignment? {
      val statement = text.trim().removeSuffix(";").removePrefix("call ").trim()
      val code = maskStrings(statement)
      if (';' in code || '\n' in code) return null
      for (sign in listOf("+", "-")) {
        if (code.endsWith(sign + sign)) return GoAssignment(statement.dropLast(2).trim(), "${statement.dropLast(2).trim()} $sign 1").takeIf { it.target.isNotEmpty() }
      }
      val equals = code.indices.firstOrNull { i ->
        code[i] == '=' && code.getOrNull(i + 1) != '=' && code.getOrNull(i - 1) !in setOf('=', '!', ':') &&
        (code.getOrNull(i - 1) !in setOf('<', '>') || code.getOrNull(i - 2) == code[i - 1])
      } ?: return null
      val operator = OPERATORS.firstOrNull { code.substring(0, equals).endsWith(it) }.orEmpty()
      val target = statement.substring(0, equals - operator.length).trim()
      val value = statement.substring(equals + 1).trim()
      if (target.isEmpty() || value.isEmpty() || hasComma(code.substring(0, equals))) return null
      return GoAssignment(target, if (operator.isEmpty()) value else "$target $operator ($value)")
    }

    /** `a, b = 1, 2` has a comma outside of the brackets. */
    private fun hasComma(code: String): Boolean {
      var depth = 0
      return code.any { c ->
        if (c in "([{") depth++ else if (c in ")]}") depth--
        c == ',' && depth == 0
      }
    }

  }
}

/** The arguments of the calls and the fields of the new structs in an expression. */
internal object GoArguments {
  private val FIELD = Regex("""^\s*\w+\s*:""")
  private val CONVERSION = Regex("""^string\s*\(""")

  /** Finds the arguments of the outer brackets. Each argument can have brackets of its own. */
  fun find(expression: String): List<IntRange> {
    val code = maskStrings(expression)
    val arguments = mutableListOf<IntRange>()
    val open = ArrayDeque<Char>()
    var start = 0
    fun add(end: Int) {
      val from = start + (FIELD.find(code.substring(start, end))?.value?.length ?: 0)
      val text = expression.substring(from, end)
      if (open.first() != '[' && text.isNotBlank()) {
        val first = from + text.indexOfFirst { !it.isWhitespace() }
        arguments += first until first + text.trim().length
      }
      start = end + 1
    }
    for ((i, c) in code.withIndex()) when (c) {
      '(', '[', '{' -> {
        open.addLast(c)
        if (open.size == 1) start = i + 1
      }
      ')', ']', '}' -> {
        if (open.size == 1) add(i)
        open.removeLastOrNull()
      }
      ',' -> if (open.size == 1) add(i)
    }
    return arguments
  }

  /** True for `a + b` and `string(a)`, where Delve makes a new value. */
  fun isCalculated(argument: String): Boolean {
    var depth = 0
    return CONVERSION.containsMatchIn(argument) || maskStrings(argument).any { c ->
      if (c in "([{") depth++ else if (c in ")]}") depth--
      c == '+' && depth == 0
    }
  }
}

private val STRING = Regex(""""(?:\\.|[^"\\])*"|`[^`]*`|'(?:\\.|[^'\\])*'""")

/** Replaces each text and each character, so that only the code has signs. The length stays the same. */
private fun maskStrings(text: String) = STRING.replace(text) { "_".repeat(it.value.length) }
