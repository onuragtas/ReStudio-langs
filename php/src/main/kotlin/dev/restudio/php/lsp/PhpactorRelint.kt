package dev.restudio.php.lsp

import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DidSaveTextDocumentParams
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.jsonrpc.messages.Message
import org.eclipse.lsp4j.jsonrpc.messages.NotificationMessage

/**
 * Finds the open documents whose Phpactor diagnostics are lost, and gives them one at a time for a new lint.
 *
 * The diagnostics engine of Phpactor 2026.10.07.0 (`DiagnosticsEngine` in phpactor/language-server) keeps only one
 * waiting document. A `didOpen`, `didChange` or `didSave` replaces the waiting document. When the lint of a document
 * runs and a new document comes, the engine discards the result of the lint. Thus, when the IDE opens some files in
 * a short time (for example the editors after a restart), only the last file gets diagnostics. The other files show
 * no problems until the user types in them (LSP probe: 5 files in 0.4 s, 1 file with diagnostics).
 *
 * The engine publishes an empty list when a lint starts, and the diagnostics when the lint ends. A clean document
 * gets only the empty list. Thus a document is "settled" when it got a non-empty list after its last change, or
 * when [settleMs] went by after the last empty list. When a different document changes and a document is not
 * settled, the document goes into the queue. When the IDE is quiet for [quietMs] and the last document is settled,
 * [next] gives the first document of the queue. The caller sends `didSave` for it: Phpactor lints a document on
 * save (`language_server.diagnostics_on_save` is `true` by default). A `didSave` does not change the document
 * version.
 *
 * Each document gets [MAX_ATTEMPTS] new lints at most until the user changes it again.
 *
 * The class keeps the URIs as the server sees them. It is thread safe.
 */
class PhpactorRelint(
  private val now: () -> Long = System::currentTimeMillis,
  private val quietMs: Long = QUIET_MS,
  private val settleMs: Long = SETTLE_MS,
) {
  private class Document(var changedAt: Long) {
    var emptyAt: Long? = null
    var reported = false
    var attempts = 0
  }

  private val documents = LinkedHashMap<String, Document>()
  private val queue = LinkedHashSet<String>()
  private val ownSaves = HashSet<String>()
  private var last: String? = null
  private var lastAt = 0L

  /** The client sent `didOpen` for [uri]. */
  @Synchronized
  fun opened(uri: String) {
    documents[uri] = Document(now())
    changed(uri, userChange = true)
  }

  /** The client sent `didChange` for [uri]. */
  @Synchronized
  fun changed(uri: String) = changed(uri, userChange = true)

  /** The client sent `didSave` for [uri]. A save that [next] gave is not a user change. */
  @Synchronized
  fun saved(uri: String) {
    if (ownSaves.remove(uri)) return
    changed(uri, userChange = true)
  }

  /** The client sent `didClose` for [uri]. */
  @Synchronized
  fun closed(uri: String) {
    documents.remove(uri)
    queue.remove(uri)
    ownSaves.remove(uri)
    if (last == uri) last = null
  }

  /** The server published [count] diagnostics for [uri]. */
  @Synchronized
  fun published(uri: String, count: Int) {
    val document = documents[uri] ?: return
    if (count > 0) document.reported = true else document.emptyAt = now()
  }

  /**
   * Reads a message between the IDE and the server: `didOpen`, `didChange`, `didSave` and `didClose` of the client,
   * and `publishDiagnostics` of the server. Returns `true` when a document waits for a new lint.
   */
  fun observe(message: Message): Boolean {
    if (message !is NotificationMessage) return false
    when (val params = message.params) {
      is DidOpenTextDocumentParams -> opened(params.textDocument.uri)
      is DidChangeTextDocumentParams -> changed(params.textDocument.uri)
      is DidSaveTextDocumentParams -> saved(params.textDocument.uri)
      is DidCloseTextDocumentParams -> closed(params.textDocument.uri)
      is PublishDiagnosticsParams -> published(params.uri, params.diagnostics.orEmpty().size)
      else -> return false
    }
    return hasQueue()
  }

  /** `true` when a document waits for a new lint. */
  @Synchronized
  fun hasQueue(): Boolean = queue.isNotEmpty()

  /**
   * Returns the document to save now, or `null` when no document waits or the time is not correct. The caller must
   * send `didSave` for the returned URI.
   */
  @Synchronized
  fun next(): String? {
    val time = now()
    if (queue.isEmpty() || time - lastAt < quietMs) return null
    val lastDocument = last?.let(documents::get)
    if (lastDocument != null && !isSettled(lastDocument, time) && time - lastAt < MAX_WAIT_MS) return null
    while (queue.isNotEmpty()) {
      val uri = queue.first()
      queue.remove(uri)
      val document = documents[uri] ?: continue
      if (document.attempts >= MAX_ATTEMPTS) continue
      document.attempts++
      ownSaves.add(uri)
      changed(uri, userChange = false)
      return uri
    }
    return null
  }

  private fun changed(uri: String, userChange: Boolean) {
    val time = now()
    for ((other, document) in documents) {
      if (other != uri && !isSettled(document, time)) queue.add(other)
    }
    queue.remove(uri)
    documents[uri]?.let { document ->
      document.changedAt = time
      document.emptyAt = null
      document.reported = false
      if (userChange) document.attempts = 0
    }
    last = uri
    lastAt = time
  }

  private fun isSettled(document: Document, time: Long): Boolean {
    if (document.reported) return true
    val emptyAt = document.emptyAt ?: return false
    return time - emptyAt >= settleMs
  }

  companion object {
    /** The time without a change before a new lint. Phpactor waits 1 s after the last change before it lints. */
    const val QUIET_MS: Long = 1_500

    /** The time after the empty list of a clean document until its lint is surely complete. */
    const val SETTLE_MS: Long = 3_000

    /** The longest wait for the last document. After this time, [next] gives the next document also when the last one is not settled. */
    const val MAX_WAIT_MS: Long = 20_000

    /** The number of new lints of a document until the next change of the user. */
    const val MAX_ATTEMPTS: Int = 2
  }
}
