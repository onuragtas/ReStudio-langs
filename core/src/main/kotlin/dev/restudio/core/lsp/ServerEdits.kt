package dev.restudio.core.lsp

import com.intellij.openapi.diagnostic.logger
import dev.restudio.core.CoreBundle
import org.eclipse.lsp4j.ApplyWorkspaceEditParams
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.MessageConsumer
import org.eclipse.lsp4j.jsonrpc.messages.Message
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.jsonrpc.messages.ResponseMessage
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** What the client does with the [WorkspaceEdit] of a rename. */
enum class RenameDecision {
  /** Give the edit to LSP4IJ. It applies the edit at once. */
  APPLY,

  /** Show the edit to the user first. The user applies or cancels it. */
  PREVIEW,

  /** All the edits are in library files. Do not apply the edit and tell the user. */
  BLOCK;

  companion object {
    /**
     * Decides for a rename edit after the library edits are removed.
     *
     * - No edit is left, but the filter removed library edits: the symbol is in a library. Block the rename.
     * - The filter removed library edits, and project edits are left: the symbol can be in a library, and the rename of
     *   only the project files can break the code. The user sees the edits that are left and decides.
     * - The rename changes more files, or creates, renames or deletes a file: the user sees each change first.
     * - A rename in one file applies at once, as an in-place rename does.
     *
     * When the user turned the preview off, the edits that are left apply at once.
     *
     * @param files the files that the edit changes now.
     * @param resourceOperations `true` when the edit creates, renames or deletes a file.
     * @param skipped the library files that the filter removed from the edit.
     * @param previewEnabled `false` when the user turned the preview off.
     */
    fun of(files: Set<String>, resourceOperations: Boolean, skipped: Set<String>, previewEnabled: Boolean): RenameDecision =
      when {
        files.isEmpty() && skipped.isNotEmpty() -> BLOCK
        files.isEmpty() -> APPLY
        !previewEnabled -> APPLY
        skipped.isNotEmpty() || files.size > 1 || resourceOperations -> PREVIEW
        else -> APPLY
      }
  }
}

/** Shows a rename edit to the user before the IDE applies it. */
fun interface RenamePreview {
  /**
   * Shows [edit] and the library files that the filter removed from it ([skipped]). Calls [done] one time, with the edit to apply (the user can remove changes) or with `null` when the
   * user cancels. [done] can run on any thread.
   */
  fun show(edit: WorkspaceEdit, params: RenameParams, skipped: Set<String>, done: (WorkspaceEdit?) -> Unit)
}

/**
 * Checks the edits that a language server sends before LSP4IJ gets them. It applies to all the servers of ReStudio.
 *
 * - It removes the edits of library files ([LibraryEdits]) from the `textDocument/rename` responses and from the
 *   `workspace/applyEdit` requests. It tells the user which files it did not change.
 * - It holds a rename response until the user accepts the edit in the preview ([RenameDecision], [RenamePreview]). When
 *   the user cancels, LSP4IJ gets the error RequestCancelled. LSP4IJ shows nothing for this error.
 *
 * The library check reads the project model, and the preview waits for the user. Thus the work runs in [execute], not
 * on the thread that reads the server output.
 *
 * [FilteringLauncherBuilder] puts [toServer] in front of the output stream and [toClient] in front of the endpoint.
 */
class ServerEdits(
  private val isLibrary: (uri: String) -> Boolean,
  private val preview: RenamePreview,
  private val notifySkipped: (Set<String>) -> Unit,
  private val previewEnabled: () -> Boolean,
  private val execute: (Runnable) -> Unit,
) {
  /** The `textDocument/rename` requests of LSP4IJ that wait for a response, by request ID. */
  private val renames = ConcurrentHashMap<String, RenameParams>()

  /** Wraps the consumer that writes to the server. It records the rename requests of LSP4IJ. */
  fun toServer(next: MessageConsumer): MessageConsumer = MessageConsumer { message ->
    if (message is RequestMessage && message.method == RENAME && !message.id.startsWith(PrepareRenameReasons.PROBE_ID_PREFIX)) {
      (message.params as? RenameParams)?.let { renames[message.id] = it }
    }
    next.consume(message)
  }

  /** Wraps the consumer that gives the messages of the server to the endpoint. */
  fun toClient(next: MessageConsumer): MessageConsumer = MessageConsumer { message ->
    when {
      message is ResponseMessage && message.id != null && renames.containsKey(message.id) -> {
        val params = renames.remove(message.id)!!
        val edit = message.result as? WorkspaceEdit
        if (message.error != null || edit == null) next.consume(message)
        else later(message, next) { once -> rename(message, edit, params, once) }
      }
      message is RequestMessage && message.method == APPLY_EDIT -> {
        val edit = (message.params as? ApplyWorkspaceEditParams)?.edit
        if (edit == null) next.consume(message)
        else later(message, next) { once ->
          removeLibraryEdits(edit)
          once.consume(message)
        }
      }
      else -> next.consume(message)
    }
  }

  private fun rename(response: ResponseMessage, edit: WorkspaceEdit, params: RenameParams, next: MessageConsumer) {
    val skipped = removeLibraryEdits(edit)
    val decision = RenameDecision.of(LibraryEdits.files(edit), LibraryEdits.hasResourceOperations(edit), skipped, previewEnabled())
    when (decision) {
      RenameDecision.APPLY -> next.consume(response)
      RenameDecision.BLOCK -> {
        response.result = null
        response.error = ResponseError(ResponseErrorCode.RequestFailed, CoreBundle.message("lsp.rename.library.only", skipped.size), null)
        next.consume(response)
      }
      RenameDecision.PREVIEW -> preview.show(edit, params, skipped) { accepted ->
        if (accepted != null) response.result = accepted
        else {
          response.result = null
          response.error = ResponseError(ResponseErrorCode.RequestCancelled, CoreBundle.message("lsp.rename.preview.cancelled"), null)
        }
        next.consume(response)
      }
    }
  }

  private fun removeLibraryEdits(edit: WorkspaceEdit): Set<String> {
    val skipped = LibraryEdits.remove(edit, isLibrary)
    if (skipped.isNotEmpty()) notifySkipped(skipped)
    return skipped
  }

  /**
   * Runs [task] in [execute]. [task] gives the message to the consumer that it gets. When [task] fails before, the
   * message goes on as it is. Thus LSP4IJ always gets one answer.
   */
  private fun later(message: Message, next: MessageConsumer, task: (MessageConsumer) -> Unit) {
    val sent = AtomicBoolean()
    val once = MessageConsumer { if (sent.compareAndSet(false, true)) next.consume(it) }
    val run = Runnable {
      try {
        task(once)
      }
      catch (_: CancellationException) {
        // The project closed while the check read the project model.
        once.consume(message)
      }
      catch (e: Exception) {
        LOG.warn("Cannot check the edit of the language server", e)
        once.consume(message)
      }
    }
    try {
      execute(run)
    }
    catch (e: Exception) {
      LOG.warn("Cannot start the check of the edit of the language server", e)
      once.consume(message)
    }
  }

  companion object {
    private val LOG = logger<ServerEdits>()
    const val RENAME: String = "textDocument/rename"
    const val APPLY_EDIT: String = "workspace/applyEdit"
  }
}
