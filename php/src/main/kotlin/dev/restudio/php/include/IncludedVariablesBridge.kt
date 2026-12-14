package dev.restudio.php.include

import org.eclipse.lsp4j.ApplyWorkspaceEditParams
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.Command
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionList
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DocumentHighlight
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.LocationLink
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentEdit
import org.eclipse.lsp4j.TextDocumentPositionParams
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.Message
import org.eclipse.lsp4j.jsonrpc.messages.NotificationMessage
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage
import org.eclipse.lsp4j.jsonrpc.messages.ResponseMessage
import java.net.URI

/**
 * Gives the language server the variables that the open files get from their includers ([IncludedDeclarations]), and
 * removes the declarations from its answers. The user sees only the text of the file.
 *
 * [observe] and [request] must see each message with the host URIs on the way to the server, and [answer] each message
 * from the server. A document change always goes out with the full text. LSP permits this for each server.
 *
 * A location in a declaration becomes the place in the includer that gives the variable its value. Thus a Cmd+click on `$app`
 * opens `$app = new Slim()` in `index.php`. [serverUri] gives the URI of a host path for the server.
 *
 * The class is thread safe. It must not need a read action: the IDE also sends a change in a write action.
 */
class IncludedVariablesBridge(private val serverUri: (path: String) -> String) {
  private class Document(val path: String, val uri: String, var version: Int, var text: String) {
    var scope: IncludedScope = IncludedScope.EMPTY
    var sent: IncludedDeclarations = IncludedDeclarations.add(text, IncludedScope.EMPTY)
  }

  private val documents = HashMap<String, Document>()

  /** The host paths of the open files. */
  @Synchronized
  fun openPaths(): List<String> = documents.values.map { it.path }.distinct()

  /**
   * Adds the declarations to a `didOpen` or a `didChange`. Returns `true` when a file was opened or changed, and the variables need a
   * new calculation.
   */
  @Synchronized
  fun observe(message: Message): Boolean {
    if (message !is NotificationMessage) return false
    when (val params = message.params) {
      is DidOpenTextDocumentParams -> {
        val item = params.textDocument
        val path = path(item.uri) ?: return false
        val document = Document(path, item.uri, item.version, item.text)
        documents[path(serverUri(path)) ?: path] = document
        return true
      }
      is DidChangeTextDocumentParams -> {
        val document = host(params.textDocument.uri) ?: return false
        // A change without content is the request of [update] to send the text again.
        val isOwn = params.contentChanges.isEmpty()
        for (change in params.contentChanges) document.text = apply(document.text, change)
        params.textDocument.version?.let { document.version = it }
        document.sent = IncludedDeclarations.add(document.text, document.scope)
        params.contentChanges = listOf(TextDocumentContentChangeEvent(document.sent.text))
        return !isOwn
      }
      is DidCloseTextDocumentParams -> documents.values.removeIf { it.path == path(params.textDocument.uri) }
    }
    return false
  }

  /**
   * Sets the variables of the open file [path]. Returns the change that the caller must send, or `null` when the
   * server already has the correct text. [observe] fills in the text of the change.
   */
  @Synchronized
  fun update(path: String, scope: IncludedScope): DidChangeTextDocumentParams? {
    val document = documents.values.firstOrNull { it.path == path } ?: return null
    if (document.scope == scope) return null
    document.scope = scope
    val next = IncludedDeclarations.add(document.text, scope)
    if (next.text == document.sent.text && next.unplaced == document.sent.unplaced) {
      document.sent = next
      return null
    }
    return DidChangeTextDocumentParams(VersionedTextDocumentIdentifier(document.uri, document.version), emptyList())
  }

  /** Removes the declarations from a message of the server. */
  @Synchronized
  fun answer(message: Message) {
    if (documents.values.none { it.sent.length > 0 || it.sent.unplaced.isNotEmpty() }) return
    when (message) {
      is ResponseMessage -> message.result = value(message.result, requests.remove(message.id))
      is NotificationMessage -> (message.params as? PublishDiagnosticsParams)?.let { params ->
        val sent = server(params.uri)?.sent ?: return
        params.diagnostics = params.diagnostics?.mapNotNull { diagnostic(it, sent) }
      }
      is RequestMessage -> (message.params as? ApplyWorkspaceEditParams)?.edit?.let(::workspaceEdit)
    }
  }

  private val requests = HashMap<String, String>()

  /** Keeps the document of a request, because the answer (for example the highlights) does not name it. */
  @Synchronized
  fun request(message: Message) {
    if (message !is RequestMessage) return
    val uri = (message.params as? TextDocumentPositionParams)?.textDocument?.uri ?: return
    if (requests.size > MAX_REQUESTS) requests.clear()
    requests[message.id] = uri
  }

  private fun value(result: Any?, uri: String?): Any? = when (result) {
    is Either<*, *> -> if (result.isLeft) Either.forLeft<Any?, Any?>(value(result.left, uri)) else Either.forRight<Any?, Any?>(value(result.right, uri))
    // Other lists go on without a change, for example the answer of the IDE to `workspace/configuration`.
    is List<*> -> when (result.firstOrNull()) {
      is Location, is LocationLink -> result.mapNotNull { value(it, uri) }.distinct()
      is DocumentHighlight, is Either<*, *>, is CompletionItem -> result.mapNotNull { value(it, uri) }
      else -> result
    }
    is Location -> location(result)
    is LocationLink -> locationLink(result)
    is DocumentHighlight -> if (startsIn(uri, result.range)) null else result
    is WorkspaceEdit -> result.also(::workspaceEdit)
    is CodeAction -> result.also { action -> action.edit?.let(::workspaceEdit) }
    is Command -> result
    is CompletionList -> result.also { list -> list.items?.forEach { value(it, uri) } }
    is CompletionItem -> result.also { item -> item.additionalTextEdits = item.additionalTextEdits?.let { edits(it, uri?.let(::anyDocument)?.sent) } }
    else -> result
  }

  private fun startsIn(uri: String?, range: Range): Boolean = uri?.let(::anyDocument)?.sent?.startsIn(range.start.line, range.start.character) == true

  private fun location(location: Location): Location? {
    val sent = server(location.uri)?.sent ?: return location
    if (!sent.startsIn(location.range.start.line, location.range.start.character)) return location
    return definition(sent, location.range.start)?.let { (uri, range) -> Location(uri, range) }
  }

  private fun locationLink(link: LocationLink): LocationLink? {
    val sent = server(link.targetUri)?.sent ?: return link
    if (!sent.startsIn(link.targetSelectionRange.start.line, link.targetSelectionRange.start.character)) return link
    val (uri, range) = definition(sent, link.targetSelectionRange.start) ?: return null
    return LocationLink(uri, range, range, link.originSelectionRange)
  }

  private fun definition(sent: IncludedDeclarations, start: Position): Pair<String, Range>? {
    val variable = sent.variableAt(start.line, start.character) ?: return null
    val target = Position(variable.line, variable.character)
    return serverUri(variable.path) to Range(target, Position(target.line, target.character + variable.name.length + 1))
  }

  private fun diagnostic(diagnostic: Diagnostic, sent: IncludedDeclarations): Diagnostic? {
    val start = diagnostic.range.start
    if (sent.startsIn(start.line, start.character)) return null
    val message = diagnostic.message?.let { if (it.isLeft) it.left else it.right?.value }.orEmpty()
    if (sent.unplaced.isNotEmpty() && message.startsWith("Undefined variable", ignoreCase = true) && sent.unplaced.any { message.contains(Regex("\\$$it\\b")) }) return null
    diagnostic.range = range(diagnostic.range, sent)
    return diagnostic
  }

  private fun workspaceEdit(edit: WorkspaceEdit) {
    edit.changes = edit.changes?.mapValues { (uri, edits) -> edits(edits, server(uri)?.sent) }
    edit.documentChanges?.forEach { change ->
      if (change.isLeft) changeDocument(change.left)
    }
  }

  private fun changeDocument(change: TextDocumentEdit) {
    val sent = server(change.textDocument.uri)?.sent ?: return
    change.edits = change.edits.filter { either ->
      val edit = if (either.isLeft) either.left else return@filter true
      edits(listOf(edit), sent).isNotEmpty()
    }
  }

  /** Removes the edits of the declarations, and moves an edit after them to the end of the line of the user. */
  private fun edits(edits: List<TextEdit>, sent: IncludedDeclarations?): List<TextEdit> {
    if (sent == null || sent.length == 0) return edits
    return edits.filter { edit ->
      val start = edit.range.start
      val end = edit.range.end
      val isInside = sent.startsIn(start.line, start.character) && end.line == start.line && end.character <= sent.column + sent.length && start != end
      if (isInside) return@filter false
      edit.range = range(edit.range, sent)
      edit.newText = edit.newText.replace(sent.inserted, "")
      true
    }
  }

  private fun range(range: Range, sent: IncludedDeclarations): Range = Range(position(range.start, sent), position(range.end, sent))

  private fun position(position: Position, sent: IncludedDeclarations): Position = Position(position.line, sent.original(position.line, position.character))

  private fun apply(text: String, change: TextDocumentContentChangeEvent): String {
    val range = change.range ?: return change.text
    return text.replaceRange(offset(text, range.start), offset(text, range.end), change.text)
  }

  private fun offset(text: String, position: Position): Int {
    var lineStart = 0
    repeat(position.line) {
      val end = text.indexOf('\n', lineStart)
      if (end < 0) return text.length
      lineStart = end + 1
    }
    val lineEnd = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
    return (lineStart + position.character).coerceAtMost(lineEnd)
  }

  private fun host(uri: String): Document? = path(uri)?.let { path -> documents.values.firstOrNull { it.path == path } }
  private fun server(uri: String): Document? = path(uri)?.let(documents::get)
  private fun anyDocument(uri: String): Document? = host(uri) ?: server(uri)

  companion object {
    private const val MAX_REQUESTS = 1_000

    /** The servers and LSP4IJ encode a URI in different ways, so the path identifies a file. */
    private fun path(uri: String): String? = runCatching { URI(uri) }.getOrNull()?.takeIf { it.scheme == "file" }?.path
  }
}
