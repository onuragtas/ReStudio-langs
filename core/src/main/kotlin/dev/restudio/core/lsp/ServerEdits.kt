package dev.restudio.core.lsp

import com.intellij.openapi.diagnostic.logger
import dev.restudio.core.CoreBundle
import org.eclipse.lsp4j.ApplyWorkspaceEditParams
import org.eclipse.lsp4j.ApplyWorkspaceEditResponse
import org.eclipse.lsp4j.Location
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

  /** The edit changes library files. Do not apply the edit and tell the user. */
  BLOCK;

  companion object {
    /**
     * Decides for a rename edit.
     *
     * - The edit changes a library file: the symbol is a library symbol, or the server renames a library symbol of the
     *   same name. Block the full rename. The rename of only the project files breaks the code: the calls change and
     *   the library declaration does not (quality cases go/rename-reject-stdlib, php/rename-reject-vendor-method).
     * - The client found places that the server does not change and that can break ([RenameWarnings]): the user sees
     *   the edit and the places first, also when the user turned the preview off.
     * - The rename changes more files, or creates, renames or deletes a file: the user sees each change first.
     * - A rename in one file applies at once, as an in-place rename does.
     *
     * @param files the files that the edit changes.
     * @param resourceOperations `true` when the edit creates, renames or deletes a file.
     * @param library the library files of [files].
     * @param warnings `true` when the client found places that the rename does not change.
     * @param previewEnabled `false` when the user turned the preview off.
     */
    fun of(files: Set<String>, resourceOperations: Boolean, library: Set<String>, warnings: Boolean, previewEnabled: Boolean): RenameDecision =
      when {
        library.isNotEmpty() -> BLOCK
        files.isEmpty() -> APPLY
        warnings -> PREVIEW
        !previewEnabled -> APPLY
        files.size > 1 || resourceOperations -> PREVIEW
        else -> APPLY
      }
  }
}

/**
 * The places that a rename does not change, but that can use the old name. For example, Phpactor does not read Blade
 * templates, so a PHP method rename does not change the calls in `*.blade.php`.
 *
 * @param text tells the user what the places are. The preview shows it above the places.
 * @param places the ranges of the old name.
 */
class RenameWarnings(val text: String, val places: List<Location>)

/** Shows a rename edit to the user before the IDE applies it. */
fun interface RenamePreview {
  /**
   * Shows [edit] and the places that the edit does not change ([warnings]). Calls [done] one time, with the edit to
   * apply (the user can remove changes) or with `null` when the user cancels. [done] can run on any thread.
   */
  fun show(edit: WorkspaceEdit, params: RenameParams, warnings: RenameWarnings?, done: (WorkspaceEdit?) -> Unit)
}

/**
 * Checks the edits that a language server sends before LSP4IJ gets them. It applies to all the servers of ReStudio.
 *
 * - It blocks a `textDocument/rename` response that changes a library file ([LibraryEdits]). LSP4IJ gets an error
 *   with the reason, and no file changes.
 * - It rejects a `workspace/applyEdit` request that changes a library file. The server gets `applied: false`, and
 *   the user gets a notification ([notifyRejected]).
 * - It holds a rename response until the user accepts the edit in the preview ([RenameDecision], [RenamePreview]). When
 *   the user cancels, LSP4IJ gets the error RequestCancelled. LSP4IJ shows nothing for this error.
 * - [warnings] finds the places that the rename does not change. The preview shows them.
 *
 * A part of an edit is never applied: the IDE applies all of the edit or nothing.
 *
 * The library check reads the project model, and the preview waits for the user. Thus the work runs in [execute], not
 * on the thread that reads the server output.
 *
 * [FilteringLauncherBuilder] puts [toServer] in front of the output stream and [toClient] in front of the endpoint.
 */
class ServerEdits(
  private val isLibrary: (uri: String) -> Boolean,
  private val preview: RenamePreview,
  private val notifyRejected: (Set<String>) -> Unit,
  private val previewEnabled: () -> Boolean,
  private val execute: (Runnable) -> Unit,
  private val warnings: (RenameParams) -> RenameWarnings? = { null },
) {
  /** The `textDocument/rename` requests of LSP4IJ that wait for a response, by request ID. */
  private val renames = ConcurrentHashMap<String, RenameParams>()

  /** Writes to the server. [toServer] sets it. */
  @Volatile
  private var serverOutput: MessageConsumer? = null

  /** Wraps the consumer that writes to the server. It records the rename requests of LSP4IJ. */
  fun toServer(next: MessageConsumer): MessageConsumer {
    serverOutput = next
    return MessageConsumer { message ->
      if (message is RequestMessage && message.method == RENAME && !message.id.startsWith(PrepareRenameReasons.PROBE_ID_PREFIX)) {
        (message.params as? RenameParams)?.let { renames[message.id] = it }
      }
      next.consume(message)
    }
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
        else later(message, next) { once -> applyEdit(message, edit, once) }
      }
      else -> next.consume(message)
    }
  }

  private fun rename(response: ResponseMessage, edit: WorkspaceEdit, params: RenameParams, next: MessageConsumer) {
    val files = LibraryEdits.files(edit)
    val library = LibraryEdits.libraryFiles(edit, isLibrary)
    val found = if (library.isEmpty() && files.isNotEmpty()) warnings(params)?.takeIf { it.places.isNotEmpty() } else null
    when (RenameDecision.of(files, LibraryEdits.hasResourceOperations(edit), library, found != null, previewEnabled())) {
      RenameDecision.APPLY -> next.consume(response)
      RenameDecision.BLOCK -> {
        response.result = null
        response.error = ResponseError(
          ResponseErrorCode.RequestFailed,
          CoreBundle.message("lsp.rename.library", library.size, LibraryEdits.names(library)),
          null,
        )
        next.consume(response)
      }
      RenameDecision.PREVIEW -> preview.show(edit, params, found) { accepted ->
        if (accepted != null) response.result = accepted
        else {
          response.result = null
          response.error = ResponseError(ResponseErrorCode.RequestCancelled, CoreBundle.message("lsp.rename.preview.cancelled"), null)
        }
        next.consume(response)
      }
    }
  }

  /**
   * Gives a `workspace/applyEdit` request to LSP4IJ when it changes no library file. Else the server gets the answer
   * `applied: false` with the reason, and LSP4IJ does not get the request.
   */
  private fun applyEdit(request: RequestMessage, edit: WorkspaceEdit, next: MessageConsumer) {
    val library = LibraryEdits.libraryFiles(edit, isLibrary)
    val output = serverOutput
    if (library.isEmpty() || output == null) return next.consume(request)
    val reason = CoreBundle.message("lsp.edit.library.reason", library.size, LibraryEdits.names(library))
    output.consume(ResponseMessage().apply {
      id = request.id
      result = ApplyWorkspaceEditResponse(false).apply { failureReason = reason }
    })
    notifyRejected(library)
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
