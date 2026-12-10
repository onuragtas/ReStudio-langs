package dev.restudio.core.lsp

import com.intellij.util.concurrency.AppExecutorUtil
import dev.restudio.core.CoreBundle
import org.eclipse.lsp4j.PrepareRenameParams
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.jsonrpc.MessageConsumer
import org.eclipse.lsp4j.jsonrpc.messages.Message
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.jsonrpc.messages.ResponseMessage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Gives the user the reason when a language server rejects `textDocument/prepareRename`.
 *
 * LSP4IJ shows "The element can't be renamed." when the result is `null`. When the response is an error, it shows the
 * message of the error. The recorded traffic (`tools/lsp-probe`, case field `prepareRename`) shows:
 * - gopls sends `null`. It gives the reason only in the error of `textDocument/rename`, for example "no identifier found".
 * - Phpactor and Roslyn LS send `null`, and `textDocument/rename` gives no reason.
 * - vtsls sends the error -32603 with the text "Request textDocument/prepareRename failed unexpectedly without providing
 *   any details.".
 *
 * Thus, when the result is `null` or the error has no details, this class holds the response and sends
 * `textDocument/rename` for the same position. The server only calculates the edit; the client does not apply it.
 * Then the class changes the held response to an error. The text of the error is the reason from the server, or a text
 * that names the server when the server gives no reason. LSP4IJ then shows this text in the editor hint.
 *
 * [FilteringLauncherBuilder] puts [toServer] in front of the output stream and [toClient] in front of the endpoint.
 */
class PrepareRenameReasons(
  private val serverName: () -> String,
  private val schedule: (delayMs: Long, task: Runnable) -> Unit = { delayMs, task ->
    AppExecutorUtil.getAppScheduledExecutorService().schedule(task, delayMs, TimeUnit.MILLISECONDS)
  },
) {
  /** The `textDocument/prepareRename` requests that wait for a response, by request ID. */
  private val requests = ConcurrentHashMap<String, PrepareRenameParams>()

  /** The held `null` responses, by the ID of the `textDocument/rename` request that asks for the reason. */
  private val held = ConcurrentHashMap<String, Held>()

  @Volatile
  private var output: MessageConsumer? = null

  private class Held(val response: ResponseMessage, val client: MessageConsumer)

  /** Wraps the consumer that writes to the server. It records the IDs of the `textDocument/prepareRename` requests. */
  fun toServer(next: MessageConsumer): MessageConsumer = MessageConsumer { message ->
    if (message is RequestMessage && message.method == PREPARE_RENAME) {
      (message.params as? PrepareRenameParams)?.let { requests[message.id] = it }
    }
    next.consume(message)
  }

  /**
   * Sets the consumer that sends a message to the server through all the wrappers. Thus the trace also shows the
   * requests of this class.
   */
  fun setOutput(chain: MessageConsumer) {
    output = chain
  }

  /** Wraps the consumer that gives the messages of the server to the endpoint. */
  fun toClient(next: MessageConsumer): MessageConsumer = MessageConsumer { message -> receive(message, next) }

  private fun receive(message: Message, next: MessageConsumer) {
    if (message !is ResponseMessage) return next.consume(message)
    val id = message.id ?: return next.consume(message)
    held.remove(id)?.let { holder ->
      // This is the response to the rename request of this class. The endpoint does not know its ID.
      release(holder, message.error?.message?.takeIf(::isReason))
      return
    }
    val params = requests.remove(id) ?: return next.consume(message)
    val error = message.error
    when {
      error != null && error.code in KEEP_ERROR_CODES -> next.consume(message)
      error != null && isReason(error.message) -> {
        error.message = CoreBundle.message("lsp.rename.rejected", serverName(), error.message.trim())
        next.consume(message)
      }
      error != null || message.result == null -> askReason(id, params, message, next)
      else -> next.consume(message)
    }
  }

  private fun askReason(id: String, params: PrepareRenameParams, response: ResponseMessage, next: MessageConsumer) {
    val chain = output
    if (chain == null) {
      reject(response, null, next)
      return
    }
    val probeId = PROBE_ID_PREFIX + id
    held[probeId] = Held(response, next)
    schedule(TIMEOUT_MS, Runnable { held.remove(probeId)?.let { release(it, null) } })
    val rename = RequestMessage().apply {
      this.id = probeId
      method = RENAME
      this.params = RenameParams(TextDocumentIdentifier(params.textDocument.uri), params.position, PROBE_NAME)
    }
    try {
      chain.consume(rename)
    }
    catch (e: Exception) {
      held.remove(probeId)?.let { release(it, null) }
    }
  }

  private fun release(holder: Held, reason: String?) = reject(holder.response, reason, holder.client)

  private fun reject(response: ResponseMessage, reason: String?, next: MessageConsumer) {
    val text = if (reason != null) CoreBundle.message("lsp.rename.rejected", serverName(), reason.trim())
    else CoreBundle.message("lsp.rename.rejected.no.reason", serverName())
    response.result = null
    response.error = ResponseError(ResponseErrorCode.RequestFailed, text, null)
    next.consume(response)
  }

  companion object {
    const val PREPARE_RENAME: String = "textDocument/prepareRename"
    const val RENAME: String = "textDocument/rename"

    /** The prefix of the IDs of the rename requests of this class. A server does not use it. */
    const val PROBE_ID_PREFIX: String = "restudio-rename-reason-"

    /** A new name that each language accepts. The server checks the position before the name. */
    const val PROBE_NAME: String = "renamed"

    /** After this time, the user gets the text without a reason. */
    const val TIMEOUT_MS: Long = 3000

    /** LSP4IJ ignores these errors and shows nothing. They stay as they are. */
    private val KEEP_ERROR_CODES = setOf(ResponseErrorCode.RequestCancelled.value, ResponseErrorCode.ContentModified.value)

    /** The text of `vscode-jsonrpc` when a handler fails without an error message. vtsls sends it. */
    private val NO_DETAILS = Regex("""^Request \S+ failed unexpectedly without providing any details\.?$""")

    /** Returns `true` when [message] tells the user something. */
    fun isReason(message: String?): Boolean = !message.isNullOrBlank() && !NO_DETAILS.matches(message.trim())
  }
}
