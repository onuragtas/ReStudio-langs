package dev.restudio.core.dap

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.redhat.devtools.lsp4ij.dap.DAPDebugProcess
import com.redhat.devtools.lsp4ij.dap.DebugMode
import com.redhat.devtools.lsp4ij.dap.client.DAPClient
import com.redhat.devtools.lsp4ij.dap.client.DAPStackFrame
import com.redhat.devtools.lsp4ij.settings.ServerTrace
import org.eclipse.lsp4j.debug.EvaluateArgumentsContext
import org.eclipse.lsp4j.debug.EvaluateResponse
import org.eclipse.lsp4j.debug.ModuleEventArguments
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Helps a debug adapter with an expression that it cannot evaluate, for example a function call in Delve.
 * One object belongs to one debug session.
 */
interface ExpressionEvaluation {
  /**
   * The adapter did not evaluate [expression] and gave [error]. Returns an other evaluation, or null to show [error].
   * The mouse over the code never calls this, because an evaluation here can change the program.
   */
  fun retry(client: ExpressionClient, expression: String, frameId: Int?, context: String, error: ResponseErrorException): CompletableFuture<EvaluateResponse>?
}

/**
 * The DAP client of all adapters that the plugins register.
 *
 * It gives a failed expression to [evaluation], and it shows the reason of the adapter. LSP4IJ shows only the short
 * message, and for Delve this is always "Unable to evaluate expression". The reason is in the body of the response.
 */
class ExpressionClient(
  private val process: DAPDebugProcess,
  dapParameters: Map<String, Any>,
  isDebug: Boolean,
  debugMode: DebugMode,
  serverTrace: ServerTrace,
  parentClient: DAPClient?,
  private val evaluation: ExpressionEvaluation?,
  /** The adapter prints a line break in a string as `\n`. It is false for PHP, which prints the line break itself. */
  val escapesText: Boolean = true,
) : DAPClient(process, dapParameters, isDebug, debugMode, serverTrace, parentClient) {
  private val modules = CopyOnWriteArraySet<String>()

  /** The paths of the modules that the adapter reported, for example the assemblies of a .NET program. */
  val modulePaths: Set<String> get() = modules

  /** The frame that the user looks at. */
  val currentFrame: DAPStackFrame? get() = process.currentDapStackFrame

  override fun module(args: ModuleEventArguments) {
    args.module?.path?.let(modules::add)
  }

  override fun evaluate(expression: String, frameId: Int?, context: String): CompletableFuture<EvaluateResponse> =
    ask(expression, frameId, context).recover { error ->
      val other = if (context == EvaluateArgumentsContext.HOVER) null else evaluation?.retry(this, expression, frameId, context, error)
      other ?: CompletableFuture.failedFuture(error)
    }

  /** Asks only the adapter. A failure is a [ResponseErrorException] with the reason of the adapter when it gives one. */
  fun ask(expression: String, frameId: Int?, context: String): CompletableFuture<EvaluateResponse> =
    super.evaluate(expression, frameId, context).recover { CompletableFuture.failedFuture(withReason(it)) }

  companion object {
    /** Calls [next] when this fails with an answer of the adapter. An other failure stays as it is. */
    fun <T> CompletableFuture<T>.recover(next: (ResponseErrorException) -> CompletableFuture<T>): CompletableFuture<T> =
      handle { result, failure ->
        when (val error = (failure as? CompletionException)?.cause ?: failure) {
          null -> CompletableFuture.completedFuture(result)
          is ResponseErrorException -> next(error)
          else -> CompletableFuture.failedFuture(error)
        }
      }.thenCompose { it }

    fun error(message: String): ResponseErrorException = ResponseErrorException(ResponseError(0, message, null))

    private fun withReason(error: ResponseErrorException): ResponseErrorException =
      reason(error.responseError?.data)?.let(::error) ?: error

    /** Reads `body.error.format` of the response and puts its variables in. */
    internal fun reason(data: Any?): String? {
      val json = data as? JsonElement ?: data?.let { runCatching { Gson().toJsonTree(it) }.getOrNull() }
      val error = (json as? JsonObject)?.get("error") as? JsonObject ?: return null
      val format = error.get("format")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() } ?: return null
      val variables = error.get("variables") as? JsonObject
      return variables?.entrySet()?.fold(format) { text, (name, value) -> text.replace("{$name}", if (value.isJsonPrimitive) value.asString else value.toString()) } ?: format
    }
  }
}
