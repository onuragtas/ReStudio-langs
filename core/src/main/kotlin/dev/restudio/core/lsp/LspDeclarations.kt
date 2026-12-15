package dev.restudio.core.lsp

import com.intellij.model.Symbol
import com.intellij.model.psi.PsiSymbolDeclaration
import com.intellij.model.psi.PsiSymbolDeclarationProvider
import com.intellij.model.psi.PsiSymbolService
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.redhat.devtools.lsp4ij.LSPIJUtils
import com.redhat.devtools.lsp4ij.features.highlight.LSPTargetElementEvaluator
import com.redhat.devtools.lsp4ij.features.semanticTokens.viewProvider.LSPSemanticTokenPsiElement
import com.redhat.devtools.lsp4ij.usages.LSPUsageTriggeredPsiElement
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.LocationLink
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentPositionParams
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.Message
import org.eclipse.lsp4j.jsonrpc.messages.NotificationMessage
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage
import org.eclipse.lsp4j.jsonrpc.messages.ResponseMessage
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps the declarations that a language server reported for a Cmd+click.
 *
 * A Cmd+click sends `textDocument/definition`. When the result contains the position of the request, the caret is on
 * the declaration itself, and the IDE must show the usages. LSP4IJ then searches the usages at the semantic token
 * under the caret. A server without semantic tokens (gopls by default, Phpactor) gives LSP4IJ one element for the whole
 * file, so LSP4IJ searches at position 0,1 and finds no usage. [LspDeclarationProvider] gives the word under the caret
 * to the IDE as the declaration instead.
 */
@Service(Service.Level.PROJECT)
class LspDeclarations {
  /** The positions on a declaration in the current text of each file. The key is the host path of the file. */
  private val declarations = ConcurrentHashMap<String, Set<Position>>()

  /** Records the declaration [position] in the file [path], or removes the declarations of the file when it is null. */
  fun record(path: String, position: Position?) {
    if (position != null) declarations.merge(path, setOf(position)) { old, new -> old + new } else declarations.remove(path)
  }

  /** Returns the declaration positions in the file [path]. */
  fun declarations(path: String): Set<Position> = declarations[path].orEmpty()

  companion object {
    fun getInstance(project: Project): LspDeclarations = project.service()

    /** Returns the word at [offset] when it is a recorded declaration of [file], or null. */
    fun wordAt(file: PsiFile, document: Document, offset: Int): TextRange? {
      val positions = file.virtualFile?.let { getInstance(file.project).declarations(it.path) }.orEmpty()
      if (positions.isEmpty()) return null
      return LSPIJUtils.getWordRangeAt(document, file, offset)
        ?.takeIf { word -> positions.any { word.containsOffset(LSPIJUtils.toOffset(it, document)) } }
    }

    /** Returns the ranges in [result] that are in the file [uri]. The result is a location, a list of them, or links. */
    fun ranges(result: Any?, uri: String): List<Range> {
      val items = when (result) {
        is Either<*, *> -> listOfNotNull(result.left, result.right).flatMap { it as? List<*> ?: listOf(it) }
        is List<*> -> result
        else -> listOf(result)
      }
      return items.mapNotNull { item ->
        when (item) {
          is Location -> item.range.takeIf { sameUri(item.uri, uri) }
          is LocationLink -> item.targetRange.takeIf { sameUri(item.targetUri, uri) }
          else -> null
        }
      }
    }

    private fun sameUri(a: String, b: String): Boolean =
      a == b || runCatching { URI(a).path == URI(b).path }.getOrDefault(false)

    internal fun Range.contains(position: Position): Boolean =
      compare(start, position) <= 0 && compare(position, end) <= 0

    private fun compare(a: Position, b: Position): Int =
      if (a.line != b.line) a.line.compareTo(b.line) else a.character.compareTo(b.character)
  }
}

/**
 * Finds the definition requests of one server connection whose result contains the request position.
 *
 * Each move of the mouse with the link key sends a request, and LSP4IJ sends them from more than one thread. So the
 * request of the click can leave before the request of an earlier move, and the answers have no useful order. For this
 * reason, a declaration stays until the text of the file changes, and no other answer removes it.
 *
 * The request IDs are unique only in one connection, so each connection has its own tracker.
 */
class DefinitionTracker(private val record: (path: String, position: Position?) -> Unit) {
  private val requests = ConcurrentHashMap<String, Request>()

  /** Returns the URI of [message] when [observe] needs it. Call it before a filter changes the URI. */
  fun hostUri(message: Message): String? = definitionParams(message)?.textDocument?.uri ?: textChangeUri(message)

  /**
   * Reads [message] after the filters. It removes the result of a definition request that is the place of the request.
   * [hostUri] is the result of [hostUri] for the message before the filters. A
   * filter can change the URI for the server, for example to the path in a Docker container.
   */
  fun observe(message: Message, hostUri: String?) {
    when (message) {
      is RequestMessage -> {
        val params = definitionParams(message) ?: return
        val path = hostUri?.let { runCatching { URI(it).path }.getOrNull() } ?: return
        requests[message.id] = Request(path, params.textDocument.uri, params.position)
      }
      is NotificationMessage -> {
        if (textChangeUri(message) == null) return
        val path = hostUri?.let { runCatching { URI(it).path }.getOrNull() } ?: return
        // The answer to a request before the change has a position in the old text.
        requests.values.forEach { if (it.path == path) it.oldText = true }
        record(path, null)
      }
      is ResponseMessage -> {
        val request = requests.remove(message.id) ?: return
        val declaration = LspDeclarations.ranges(message.result, request.serverUri)
          .firstOrNull { with(LspDeclarations) { it.contains(request.position) } }
        if (declaration != null && !request.oldText) record(request.path, request.position)
        // LSP4IJ goes from the name to the same name when the server gives no "declaration" modifier in its semantic
        // tokens (Roslyn LS). Without a target, the IDE asks LspDeclarationProvider and shows the usages. A range with
        // more lines can be the body that has the use (Phpactor), so it stays.
        if (declaration != null && declaration.start.line == declaration.end.line) message.result = null
      }
    }
  }

  private fun definitionParams(message: Message): TextDocumentPositionParams? =
    (message as? RequestMessage)?.takeIf { it.method == DEFINITION }?.params as? TextDocumentPositionParams

  /** Returns the URI of the file when [message] gives the server a new text of it. */
  private fun textChangeUri(message: Message): String? = when (val params = (message as? NotificationMessage)?.params) {
    is DidChangeTextDocumentParams -> params.textDocument.uri
    is DidOpenTextDocumentParams -> params.textDocument.uri
    else -> null
  }

  private class Request(val path: String, val serverUri: String, val position: Position) {
    @Volatile
    var oldText: Boolean = false
  }

  private companion object {
    const val DEFINITION = "textDocument/definition"
  }
}

/**
 * Gives the IDE the declaration under the caret that [LspDeclarations] recorded.
 *
 * It acts only in the files without a PSI of their own (TextMate and plain text) and only when LSP4IJ has no
 * declaration token at the caret. Without it, a Cmd+click on a declaration does not show the usages.
 */
class LspDeclarationProvider : PsiSymbolDeclarationProvider {
  override fun getDeclarations(element: PsiElement, offsetInElement: Int): Collection<PsiSymbolDeclaration> {
    if (offsetInElement < 0) return emptyList()
    // LSP4IJ handles a token with the "declaration" modifier.
    if (element is LSPSemanticTokenPsiElement && element.nameIdentifier != null) return emptyList()
    val file = element as? PsiFile ?: element.containingFile ?: return emptyList()
    if (file.language.id !in LANGUAGES) return emptyList()
    val virtualFile = file.virtualFile ?: return emptyList()
    val document = LSPIJUtils.getDocument(virtualFile) ?: return emptyList()
    val elementStart = element.textRange?.startOffset ?: return emptyList()
    val word = LspDeclarations.wordAt(file, document, elementStart + offsetInElement) ?: return emptyList()
    return listOf(Declaration(element, word.shiftLeft(elementStart), LSPUsageTriggeredPsiElement(file, word)))
  }

  private class Declaration(
    private val element: PsiElement,
    private val range: TextRange,
    private val target: PsiElement,
  ) : PsiSymbolDeclaration {
    override fun getDeclaringElement(): PsiElement = element
    override fun getRangeInDeclaringElement(): TextRange = range
    override fun getSymbol(): Symbol = PsiSymbolService.getInstance().asSymbol(target)
  }

  private companion object {
    /** The languages that LSP4IJ gives a structureless PSI. Other languages have their own declarations. */
    val LANGUAGES = setOf("textmate", "TEXT")
  }
}

/**
 * Removes the target of a semantic token that is its own declaration.
 *
 * [LSPTargetElementEvaluator] gives the token under the caret as the target of the token. For the IDE, this is a
 * reference with the same range as the declaration from [LspDeclarationProvider]. A reference has priority, so a
 * Cmd+click goes to the same name and does not show the usages (Roslyn LS).
 */
class LspDeclarationTargetEvaluator : LSPTargetElementEvaluator() {
  override fun adjustReferenceOrReferencedElement(
    file: PsiFile,
    editor: Editor,
    offset: Int,
    flags: Int,
    refElement: PsiElement?,
  ): PsiElement? =
    if (LspDeclarations.wordAt(file, editor.document, offset) != null) null
    else super.adjustReferenceOrReferencedElement(file, editor, offset, flags, refElement)
}
