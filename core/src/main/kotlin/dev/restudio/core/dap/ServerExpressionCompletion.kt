package dev.restudio.core.dap

import com.intellij.openapi.editor.Document
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import com.redhat.devtools.lsp4ij.DocumentContentSynchronizer
import com.redhat.devtools.lsp4ij.LSPIJUtils
import com.redhat.devtools.lsp4ij.LanguageServerItem
import com.redhat.devtools.lsp4ij.LanguageServiceAccessor
import org.eclipse.lsp4j.CompletionContext
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.CompletionTriggerKind
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentSyncKind
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import java.util.concurrent.CompletableFuture

/**
 * Asks the language servers of a source file for the completion of a debugger expression.
 *
 * Most debug adapters have no completion (Delve, netcoredbg, vscode-php-debug), and they know only the fields of a
 * value. The language server knows the functions too, but only for the text of a file. So this puts the expression at the
 * line where the program stands, asks, and takes the expression away again. The editor and the file do not change.
 *
 * The three messages go out one after another, and the caller has a read lock. So no change of the editor comes between
 * them, and the server never answers an other request from the text with the expression. The LSP probe shows that gopls,
 * Roslyn LS, Phpactor, vtsls and the Dart server answer from the text at the time of the request, and that their
 * diagnostics do not change.
 */
object ServerExpressionCompletion {
  /** The items of one server. [start] is the position of the expression in the text that the server saw. */
  class Answer(val server: LanguageServerItem, val start: Position, val items: List<CompletionItem>)

  /** Two completions at the same time must not mix their messages. */
  private val SENDING = Key.create<Any>("dev.restudio.expression.completion")

  /**
   * The version of [file] that the [server] has. The text with the expression goes with the same version. Phpactor gives
   * no methods for a text with an older version, and a newer one would be higher than the next real change.
   */
  private fun version(server: LanguageServerItem, file: VirtualFile): Int {
    val synchronizer = server.serverWrapper.getOpenedDocument(LSPIJUtils.toUri(file))?.synchronizer ?: return 1
    // LSP4IJ does not make it public.
    return VERSION.invoke(synchronizer) as Int
  }

  private val VERSION = DocumentContentSynchronizer::class.java.getDeclaredMethod("getVersion").apply { isAccessible = true }

  fun servers(file: PsiFile): CompletableFuture<List<LanguageServerItem>> =
    LanguageServiceAccessor.getInstance(file.project).getLanguageServers(file, null, null)
      .thenApply { servers -> servers.filter { it.serverCapabilities?.completionProvider != null && takesFullText(it) } }

  /** Sends the changes of the editor that still wait. The text of the server is then the text of the [file]. */
  fun flush(server: LanguageServerItem, file: VirtualFile): CompletableFuture<Void> =
    server.serverWrapper.getOpenedDocument(LSPIJUtils.toUri(file))?.synchronizer?.flushPendingChanges()
      ?: CompletableFuture.completedFuture(null)

  /**
   * Asks [server] for the items at [caret] in [expression], which stands in the [line] of [document].
   * Call it in a read action, after [flush].
   */
  fun complete(server: LanguageServerItem, file: VirtualFile, document: Document, line: Int, expression: String, caret: Int): CompletableFuture<Answer> {
    val text = document.text
    val place = ExpressionPlace.find(text, line)
    val placeLine = document.getLineNumber(place.offset)
    val start = Position(placeLine, place.offset - document.getLineStartOffset(placeLine))
    val withExpression = StringBuilder(text).insert(place.offset, expression + place.after).toString()
    val uri = LSPIJUtils.toUriAsString(file)
    val params = CompletionParams(TextDocumentIdentifier(uri), advance(start, expression.substring(0, caret)), CompletionContext(CompletionTriggerKind.Invoked))
    val documents = server.textDocumentService
    val answer = synchronized(lock(file)) {
      val version = version(server, file)
      documents.didChange(change(uri, version, withExpression))
      try {
        documents.completion(params)
      }
      finally {
        documents.didChange(change(uri, version, text))
      }
    }
    return answer.thenApply { result -> Answer(server, start, result?.map({ it }, { it.items }).orEmpty()) }
  }

  /** Moves [start] over [text]. */
  internal fun advance(start: Position, text: String): Position {
    val lines = text.split('\n')
    return if (lines.size == 1) Position(start.line, start.character + text.length) else Position(start.line + lines.size - 1, lines.last().length)
  }

  private fun lock(file: VirtualFile): Any = file.getUserData(SENDING) ?: synchronized(SENDING) {
    file.getUserData(SENDING) ?: Any().also { file.putUserData(SENDING, it) }
  }

  private fun takesFullText(server: LanguageServerItem): Boolean = server.serverWrapper.syncOptions.change.let { it != null && it != TextDocumentSyncKind.None }

  private fun change(uri: String, version: Int, text: String) =
    DidChangeTextDocumentParams(VersionedTextDocumentIdentifier(uri, version), listOf(TextDocumentContentChangeEvent(text)))
}
