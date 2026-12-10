package dev.restudio.core.lsp

import com.intellij.formatting.service.AsyncDocumentFormattingService
import com.intellij.formatting.service.AsyncFormattingRequest
import com.intellij.formatting.service.FormattingService.Feature
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.impl.DocumentImpl
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.util.ProgressIndicatorUtils
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiFile
import com.redhat.devtools.lsp4ij.LSPIJUtils
import com.redhat.devtools.lsp4ij.LanguageServiceAccessor
import com.redhat.devtools.lsp4ij.client.ExecuteLSPFeatureStatus
import com.redhat.devtools.lsp4ij.client.features.FileUriSupport
import com.redhat.devtools.lsp4ij.client.features.LSPClientFeatures
import com.redhat.devtools.lsp4ij.client.indexing.ProjectIndexingManager
import dev.restudio.core.CoreBundle
import org.eclipse.lsp4j.DocumentRangeFormattingParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextEdit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException

/**
 * Formats only some ranges of a file with `textDocument/rangeFormatting`: one request for each range.
 *
 * The IDE asks for ranges in "Reformat code" with "Only VCS changed text" (Actions on Save, the commit check and the
 * Reformat File dialog), and when the user formats a selection. Often there are many ranges: one for each changed
 * hunk. LSP4IJ 0.21.0 (`AbstractLSPFormattingService.getFormattingRange`) sends only the first range. Thus it does
 * not format the other changed lines.
 *
 * This service applies only to range requests ([Feature.FORMAT_FRAGMENTS]) and only to a file whose language server
 * supports `textDocument/rangeFormatting`. The IDE uses the first service that can format the file, and the
 * `order="first"` registration puts this service before the LSP4IJ services. For a whole file, LSP4IJ formats the
 * file as before.
 *
 * The service keeps only the edits that touch a range. Thus the lines that did not change stay as they are.
 *
 * When the server does not support range formatting (gopls), no service of LSP4IJ formats ranges. Then the IDE does
 * not change the file. gofmt has no range mode, so that is correct.
 */
open class ChangedRangesFormattingService : AsyncDocumentFormattingService() {
  override fun getFeatures(): Set<Feature> = FEATURES

  override fun canFormat(file: PsiFile, vararg features: Feature): Boolean =
    Feature.FORMAT_FRAGMENTS in features && canFormat(file)

  override fun canFormat(file: PsiFile): Boolean {
    if (ProjectIndexingManager.canExecuteLSPFeature(file) != ExecuteLSPFeatureStatus.NOW) return false
    return LanguageServiceAccessor.getInstance(file.project).hasAny(file) { isEnabled(it.clientFeatures, file) && supportsRanges(it.clientFeatures, file) }
  }

  override fun getNotificationGroupId(): String = "ReStudio"

  override fun getName(): String = CoreBundle.message("lsp.format.ranges.name")

  override fun createFormattingTask(formattingRequest: AsyncFormattingRequest): FormattingTask? {
    val file = formattingRequest.context.containingFile
    val ranges = mergeRanges(formattingRequest.formattingRanges)
    if (ranges.isEmpty()) return null
    return RangesTask(file, ranges, formattingRequest)
  }

  /**
   * Returns the function that sends one `textDocument/rangeFormatting` request, or null when no server of [file]
   * formats ranges. The function gets the range in LSP coordinates of the text that the IDE formats.
   */
  protected open fun findRangeFormatter(file: PsiFile): RangeFormatter? {
    val servers = LanguageServiceAccessor.getInstance(file.project)
      .getLanguageServers(file, { isEnabled(it, file) }, { supportsRanges(it, file) })
    val server = await(servers).firstOrNull() ?: return null
    val features = server.clientFeatures
    val uri = FileUriSupport.toString(file.virtualFile, features)
    // The options include the indent of the code style of the file (CodeStyleFormattingFeature).
    val options = features.formattingFeature.getFormattingOptions(file, null)
    return RangeFormatter { range ->
      server.textDocumentService.rangeFormatting(DocumentRangeFormattingParams(TextDocumentIdentifier(uri), options, range))
    }
  }

  /** Sends `textDocument/rangeFormatting` for one range. */
  fun interface RangeFormatter {
    fun format(range: org.eclipse.lsp4j.Range): CompletableFuture<List<TextEdit>?>
  }

  private inner class RangesTask(
    private val file: PsiFile,
    private val ranges: List<TextRange>,
    private val request: AsyncFormattingRequest,
  ) : FormattingTask {
    private val requests = CopyOnWriteArrayList<CompletableFuture<*>>()

    @Volatile
    private var cancelled = false

    override fun run() {
      try {
        val formatter = findRangeFormatter(file)
        if (formatter == null) {
          request.onTextReady(null)
          return
        }
        val text = request.documentText
        // All the requests use the same text. The server has this text, because the IDE does not change the
        // document before the result is ready. Thus the ranges and the edits use the same coordinates.
        val document = DocumentImpl(text, true)
        val futures = ranges.map { range ->
          formatter.format(LSPIJUtils.toRange(range, document)).also { requests += it }
        }
        if (cancelled) return
        val edits = ranges.zip(futures).flatMap { (range, future) -> editsInRange(document, range, await(future).orEmpty()) }
        val formatted = applyEdits(document, edits)
        request.onTextReady(if (formatted == text) null else formatted)
      }
      catch (e: ProcessCanceledException) {
        throw e
      }
      catch (e: Exception) {
        if (cancelled) return
        val cause = (e as? ExecutionException)?.cause ?: e
        LOG.info("Range formatting failed", cause)
        request.onError(CoreBundle.message("lsp.format.ranges.failed"), cause.message ?: cause.javaClass.name)
      }
    }

    override fun cancel(): Boolean {
      cancelled = true
      requests.forEach { it.cancel(true) }
      return true
    }
  }

  companion object {
    private val LOG = logger<ChangedRangesFormattingService>()
    private val FEATURES = setOf(Feature.FORMAT_FRAGMENTS)

    private fun isEnabled(features: LSPClientFeatures, file: PsiFile): Boolean = features.formattingFeature.isEnabled(file)

    private fun supportsRanges(features: LSPClientFeatures, file: PsiFile): Boolean =
      features.formattingFeature.isRangeFormattingSupported(file)

    private fun <T> await(future: CompletableFuture<T>): T = ProgressIndicatorUtils.awaitWithCheckCanceled(future)

    /** Sorts [ranges] and joins the ranges that overlap or touch. */
    fun mergeRanges(ranges: List<TextRange>): List<TextRange> {
      val result = ArrayList<TextRange>()
      for (range in ranges.sortedBy { it.startOffset }) {
        val last = result.lastOrNull()
        if (last != null && range.startOffset <= last.endOffset) {
          result[result.size - 1] = last.union(range)
        }
        else {
          result += range
        }
      }
      return result
    }

    /**
     * Returns the edits that touch [range]. A server can also edit the white space after the range: Roslyn LS
     * indents the next member (see `.lsp-traces/roslyn.jsonl`). These lines did not change, so the edits go away.
     */
    fun editsInRange(document: Document, range: TextRange, edits: List<TextEdit>): List<TextEdit> = edits.filter {
      LSPIJUtils.toOffset(it.range.start, document) <= range.endOffset && LSPIJUtils.toOffset(it.range.end, document) >= range.startOffset
    }

    /**
     * Applies the edits of all the ranges to the text of [document] and returns the new text. The document does not
     * change.
     *
     * The edits of one response do not overlap (LSP specification). The edits of two responses can overlap when a
     * server edits the white space next to a range. The first edit stays and the other edit goes away. Two equal edits
     * become one edit.
     */
    fun applyEdits(document: Document, edits: List<TextEdit>): String {
      val located = edits.map { Located(LSPIJUtils.toOffset(it.range.start, document), LSPIJUtils.toOffset(it.range.end, document), it.newText) }
        .distinct()
        .sortedWith(compareBy<Located> { it.start }.thenBy { it.end })
      val kept = ArrayList<Located>()
      for (edit in located) {
        val last = kept.lastOrNull()
        // Two inserts at the same offset also conflict: their order is not known.
        if (last != null && (edit.start < last.end || edit.start == last.start)) {
          LOG.debug("Skip an edit that overlaps an edit of a different range: $edit")
          continue
        }
        kept += edit
      }
      val text = StringBuilder(document.text)
      for (edit in kept.asReversed()) text.replace(edit.start, edit.end, edit.newText)
      return text.toString()
    }

    private data class Located(val start: Int, val end: Int, val newText: String)
  }
}
