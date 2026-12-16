package dev.restudio.go.debug

import dev.restudio.core.dap.ExpressionClient
import dev.restudio.core.dap.ExpressionEvaluation
import org.eclipse.lsp4j.debug.EvaluateResponse
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import java.util.concurrent.CompletableFuture

/**
 * Calls the functions in an expression.
 *
 * Delve calls a function only when the expression starts with `call`, so that no call is by accident. A user of the
 * Evaluate window who writes a call wants the call, and does not know this word.
 */
object DelveCalls : ExpressionEvaluation {
  private const val NEEDS_CALL = "without using 'call'"

  override fun retry(client: ExpressionClient, expression: String, frameId: Int?, context: String, error: ResponseErrorException): CompletableFuture<EvaluateResponse>? =
    if (NEEDS_CALL in error.responseError.message) client.ask("call $expression", frameId, context) else null
}
