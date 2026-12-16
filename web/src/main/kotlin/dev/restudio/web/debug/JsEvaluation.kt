package dev.restudio.web.debug

import com.google.gson.Gson
import dev.restudio.core.dap.ExpressionClient
import dev.restudio.core.dap.ExpressionClient.Companion.recover
import dev.restudio.core.dap.ExpressionEvaluation
import org.eclipse.lsp4j.debug.EvaluateResponse
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import java.util.concurrent.CompletableFuture

/**
 * Evaluates function declarations and TypeScript.
 *
 * V8 refuses a `function` declaration in a frame, and it does not know the types of TypeScript. The text runs a second time only
 * after an error of the parser, so nothing of it ran before.
 */
object JsEvaluation : ExpressionEvaluation {
  override fun retry(client: ExpressionClient, expression: String, frameId: Int?, context: String, error: ResponseErrorException): CompletableFuture<EvaluateResponse>? {
    if (!isParserError(error.responseError.message)) return null
    return client.ask(wrap(expression), frameId, context).recover { second ->
      CompletableFuture.failedFuture(if (isParserError(second.responseError.message)) error else second)
    }
  }

  /** `JSON.parse` also throws a `SyntaxError`, but then the code ran. */
  internal fun isParserError(message: String): Boolean =
    "SyntaxError" in message && "JSON" !in message || "cannot be declared with 'var'" in message

  /**
   * In strict code, `eval` has an own scope for declarations, and it can still change the variables of the frame.
   * Node 22.13 and later can remove the types. Its warning about this function does not belong in the output of the program.
   */
  internal fun wrap(expression: String): String =
    """eval('"use strict";\n' + ((code) => { try { const warn = process.emitWarning; process.emitWarning = () => {}; """ +
    """try { return process.getBuiltinModule('node:module').stripTypeScriptTypes(code) } finally { process.emitWarning = warn } } """ +
    """catch { return code } })(${Gson().toJson(expression)}))"""
}
