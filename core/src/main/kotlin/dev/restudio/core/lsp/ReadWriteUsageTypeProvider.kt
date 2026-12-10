package dev.restudio.core.lsp

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.util.ProgressIndicatorUtils
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.usages.UsageTarget
import com.intellij.usages.impl.rules.UsageType
import com.intellij.usages.impl.rules.UsageTypeProviderEx
import com.redhat.devtools.lsp4ij.LSPIJUtils
import com.redhat.devtools.lsp4ij.features.highlight.LSPDocumentHighlightParams
import com.redhat.devtools.lsp4ij.features.highlight.LSPHighlightSupport
import com.redhat.devtools.lsp4ij.usages.LSPUsagePsiElement
import org.eclipse.lsp4j.DocumentHighlightKind
import org.eclipse.lsp4j.TextDocumentIdentifier
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/**
 * Puts the references of a Find Usages result in the groups "Value read" and "Value write".
 *
 * LSP4IJ 0.21.0 (`LSPUsageTypeProvider`) puts all the results of `textDocument/references` in one group "References".
 * The reference result has no read or write data. The `textDocument/documentHighlight` result has it: each range has
 * the kind `Read`, `Write` or `Text`. This provider asks for the highlights at the position of the reference and uses
 * the kind of the same range. For `Text`, or when the server gives no kind, LSP4IJ keeps its group.
 *
 * The recorded kinds (LSP probe, cases `*-library` and `*-library-workspace`):
 * - gopls: `Write` for `x := 1` and `x = 2`, `Read` for the other uses of a variable, `Text` for a function.
 * - Roslyn LS: `Text` for the declaration with a value, `Read` for the other uses.
 * - vtsls: `Read` for a `const` declaration, `Text` for a use in JSX.
 * - Phpactor: `Text` for the class in `use`, `Read` for a call.
 * - csharp-ls: `Read` for all the uses.
 *
 * It must come before the provider of LSP4IJ, because the platform uses the first type that it gets.
 */
class ReadWriteUsageTypeProvider : UsageTypeProviderEx {
  override fun getUsageType(element: PsiElement): UsageType? = getUsageType(element, UsageTarget.EMPTY_ARRAY)

  override fun getUsageType(element: PsiElement, targets: Array<out UsageTarget>): UsageType? {
    if (element !is LSPUsagePsiElement || element.kind != LSPUsagePsiElement.UsageKind.references) return null
    val file = element.containingFile ?: return null
    return usageType(HighlightKinds.kindOf(file, element.textRange) { offset -> load(file, offset) })
  }

  companion object {
    private val LOG = logger<ReadWriteUsageTypeProvider>()

    /** The time that a usage waits for the highlights of the server. */
    private const val TIMEOUT_SECONDS = 5L

    /** The usage type of a highlight [kind], or null when LSP4IJ must keep its own type. */
    fun usageType(kind: DocumentHighlightKind?): UsageType? = when (kind) {
      DocumentHighlightKind.Write -> UsageType.WRITE
      DocumentHighlightKind.Read -> UsageType.READ
      else -> null
    }

    /**
     * Sends `textDocument/documentHighlight` at [offset] of [file]. It uses a new [LSPHighlightSupport], because the
     * support of the file is for the caret of the editor: a request at a different offset stops the other request.
     */
    private fun load(file: PsiFile, offset: Int): List<Pair<TextRange, DocumentHighlightKind>>? {
      val document = LSPIJUtils.getDocument(file.virtualFile ?: return null) ?: return null
      val params = LSPDocumentHighlightParams(TextDocumentIdentifier(), LSPIJUtils.toPosition(offset, document), offset)
      val future = LSPHighlightSupport(file).getHighlights(params)?.orTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS) ?: return null
      val highlights = try {
        ProgressIndicatorUtils.awaitWithCheckCanceled(future)
        future.getNow(null)
      } catch (e: ProcessCanceledException) {
        throw e
      } catch (e: CancellationException) {
        return null
      } catch (e: ExecutionException) {
        LOG.debug("No document highlights for ${file.name}", e)
        return null
      } catch (e: RuntimeException) {
        // awaitWithCheckCanceled gives the cause of a failed future, for example a timeout.
        LOG.debug("No document highlights for ${file.name}", e)
        return null
      } ?: return null
      return highlights.mapNotNull { highlight ->
        LSPIJUtils.toTextRange(highlight.range, document)?.let { it to (highlight.kind ?: DocumentHighlightKind.Text) }
      }
    }
  }
}

/**
 * Keeps the highlight kinds of the ranges of a file until the file changes.
 *
 * Find Usages asks for the type of each usage. One `textDocument/documentHighlight` result gives the kinds of all the
 * ranges of the symbol in the file. Thus the next usages in the same file need no request.
 */
object HighlightKinds {
  private class Kinds(val stamp: Long) {
    val ranges = ConcurrentHashMap<TextRange, DocumentHighlightKind>()
  }

  private val KEY = Key.create<Kinds>("restudio.highlightKinds")

  /**
   * The highlight kind of [range] in [file]. When the kind is not known, [load] gets the highlights at the start of
   * [range]. A range that the highlights do not contain gets the kind `Text`, so the next call does not load again.
   */
  fun kindOf(file: PsiFile, range: TextRange, load: (Int) -> List<Pair<TextRange, DocumentHighlightKind>>?): DocumentHighlightKind? {
    // The ranges come from the document, and the document changes before the PSI.
    val stamp = file.viewProvider.document?.modificationStamp ?: file.modificationStamp
    val kinds = file.getUserData(KEY)?.takeIf { it.stamp == stamp } ?: Kinds(stamp).also { file.putUserData(KEY, it) }
    kinds.ranges[range]?.let { return it }
    val highlights = load(range.startOffset) ?: return null
    for ((highlightRange, kind) in highlights) kinds.ranges[highlightRange] = kind
    return kinds.ranges.getOrPut(range) { DocumentHighlightKind.Text }
  }
}
