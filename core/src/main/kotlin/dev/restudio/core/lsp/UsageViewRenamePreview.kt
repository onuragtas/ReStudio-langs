package dev.restudio.core.lsp

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import com.intellij.usageView.UsageInfo
import com.intellij.usages.Usage
import com.intellij.usages.UsageInfo2UsageAdapter
import com.intellij.usages.UsageTarget
import com.intellij.usages.UsageViewManager
import com.intellij.usages.UsageViewPresentation
import com.intellij.util.concurrency.AppExecutorUtil
import dev.restudio.core.CoreBundle
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.ResourceOperation
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.WorkspaceEdit
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** One change of a [WorkspaceEdit]: a text edit in a file, or a file operation. */
sealed interface EditPart {
  val uri: String

  /** [edit] is the element of the edit list: a [TextEdit], or an `Either` of a text edit and a snippet edit. */
  class Text(override val uri: String, val edit: Any, val range: Range) : EditPart

  class Operation(override val uri: String, val operation: ResourceOperation) : EditPart
}

/** Lists and removes the parts of a [WorkspaceEdit]. */
object EditParts {
  fun of(edit: WorkspaceEdit): List<EditPart> {
    val parts = mutableListOf<EditPart>()
    edit.changes?.forEach { (uri, edits) -> edits.forEach { parts += EditPart.Text(uri, it, it.range) } }
    edit.documentChanges?.forEach { change ->
      if (change.isLeft) change.left.edits.forEach { item ->
        val range = if (item.isLeft) item.left.range else item.right.range
        parts += EditPart.Text(change.left.textDocument.uri, item, range)
      }
      else LibraryEdits.uris(change).firstOrNull()?.let { parts += EditPart.Operation(it, change.right) }
    }
    return parts
  }

  /** Changes [edit] in place. It removes the edits and the operations of [removed] (by identity). */
  fun remove(edit: WorkspaceEdit, removed: Collection<EditPart>) {
    if (removed.isEmpty()) return
    val texts = identitySet(removed.filterIsInstance<EditPart.Text>().map { it.edit })
    val operations = identitySet(removed.filterIsInstance<EditPart.Operation>().map { it.operation })
    edit.changes = edit.changes?.mapValues { (_, edits) -> edits.filter { it !in texts } }?.filterValues { it.isNotEmpty() }
    edit.documentChanges = edit.documentChanges?.mapNotNull { change ->
      if (change.isRight) change.takeIf { change.right !in operations }
      else {
        change.left.edits = change.left.edits.filter { it !in texts }
        change.takeIf { change.left.edits.isNotEmpty() }
      }
    }
  }

  private fun identitySet(items: List<Any>): Set<Any> =
    Collections.newSetFromMap(IdentityHashMap<Any, Boolean>()).also { it.addAll(items) }
}

/**
 * Shows a rename edit in the usage view of the platform, as the preview of a platform refactoring. Each text edit
 * and each file operation is one usage. The user can exclude usages, and then click "Do Refactor" or "Cancel".
 *
 * The edit applies only after the user clicks "Do Refactor". When the user closes the view in another way, the rename
 * is cancelled.
 */
class UsageViewRenamePreview(
  private val project: Project,
  private val serverName: () -> String,
  private val findFile: (uri: String) -> VirtualFile?,
) : RenamePreview {
  override fun show(edit: WorkspaceEdit, params: RenameParams, warnings: RenameWarnings?, done: (WorkspaceEdit?) -> Unit) {
    val once = AtomicBoolean()
    // The first answer wins. LSP4IJ applies the edit in a write command after it gets the response, so the answer
    // does not go on in the current thread (it can be the EDT in an action of the usage view).
    val finish = { result: WorkspaceEdit? ->
      if (once.compareAndSet(false, true)) ApplicationManager.getApplication().executeOnPooledThread { done(result) }
    }
    ReadAction.nonBlocking<Triple<List<Pair<Usage, EditPart>>, List<Usage>, Map<Document, CharSequence>>> {
      Triple(usages(edit), warningUsages(warnings), texts(edit))
    }
      .expireWith(project)
      .finishOnUiThread(ModalityState.nonModal()) { (usages, warned, texts) -> showView(edit, params, warnings, usages, warned, texts, finish) }
      .submit(AppExecutorUtil.getAppExecutorService())
      .onError { error ->
        LOG.warn("Cannot show the rename preview", error)
        finish(null)
      }
      .onProcessed { if (project.isDisposed) finish(null) }
  }

  /** The texts of the files that [edit] changes. */
  private fun texts(edit: WorkspaceEdit): Map<Document, CharSequence> =
    EditParts.of(edit).filterIsInstance<EditPart.Text>().map { it.uri }.distinct()
      .mapNotNull { uri -> findFile(uri)?.let { FileDocumentManager.getInstance().getDocument(it) } }
      .associateWith { it.immutableCharSequence }

  private fun usages(edit: WorkspaceEdit): List<Pair<Usage, EditPart>> =
    EditParts.of(edit).mapNotNull { part ->
      val file = findFile(part.uri) ?: return@mapNotNull null
      val psiFile = PsiManager.getInstance(project).findFile(file) ?: return@mapNotNull null
      val info = when (part) {
        is EditPart.Operation -> UsageInfo(psiFile)
        is EditPart.Text -> {
          val document = FileDocumentManager.getInstance().getDocument(file) ?: return@mapNotNull null
          val start = offset(document, part.range.start)
          val end = maxOf(start, offset(document, part.range.end))
          UsageInfo(psiFile, start, end)
        }
      }
      UsageInfo2UsageAdapter(info) to part
    }

  /**
   * The places of [warnings] as non-code usages. The usage view shows them in a separate group with the text of
   * [warnings]. They are not edits: to exclude them changes nothing.
   */
  private fun warningUsages(warnings: RenameWarnings?): List<Usage> =
    warnings?.places.orEmpty().mapNotNull { place ->
      val file = findFile(place.uri) ?: return@mapNotNull null
      val psiFile = PsiManager.getInstance(project).findFile(file) ?: return@mapNotNull null
      val document = FileDocumentManager.getInstance().getDocument(file) ?: return@mapNotNull null
      val start = offset(document, place.range.start)
      UsageInfo2UsageAdapter(UsageInfo(psiFile, start, maxOf(start, offset(document, place.range.end)), true))
    }

  private fun showView(
    edit: WorkspaceEdit,
    params: RenameParams,
    warnings: RenameWarnings?,
    usages: List<Pair<Usage, EditPart>>,
    warned: List<Usage>,
    texts: Map<Document, CharSequence>,
    finish: (WorkspaceEdit?) -> Unit,
  ) {
    if (project.isDisposed) return finish(null)
    // The IDE cannot show the files (for example, they are not on this computer). LSP4IJ applies the edit as before.
    if (usages.isEmpty()) return finish(edit)
    val presentation = UsageViewPresentation().apply {
      tabText = CoreBundle.message("lsp.rename.preview.tab", params.newName)
      targetsNodeText = CoreBundle.message("lsp.rename.preview.targets", serverName())
      codeUsagesString = CoreBundle.message("lsp.rename.preview.edits", params.newName)
      if (warnings != null) nonCodeUsagesString = warnings.text
      isShowCancelButton = true
      isOpenInNewTab = true
      isShowReadOnlyStatusAsRed = true
    }
    val parts = usages.toMap()
    val shown = usages.map { it.first } + warned
    val view = UsageViewManager.getInstance(project).showUsages(UsageTarget.EMPTY_ARRAY, shown.toTypedArray(), presentation)
    view.addPerformOperationAction(
      {
        if (texts.any { (document, text) -> !StringUtil.equals(document.immutableCharSequence, text) }) {
          // The view closes after this, and that cancels the rename.
          Messages.showErrorDialog(project, CoreBundle.message("lsp.rename.preview.changed"), presentation.tabText)
          return@addPerformOperationAction
        }
        EditParts.remove(edit, view.excludedUsages.mapNotNull { parts[it] })
        finish(edit)
      },
      null,
      // An empty text switches off the check of the platform. That check refuses the rename after a change of any file
      // of the project, for example when the IDE saves its settings. The check above looks only at the files of the edit.
      "",
      CoreBundle.message("lsp.rename.preview.apply"),
      false,
      // The edit needs no index. Without this, the button stays off when the IDE updates its index while the view opens.
      true,
    )
    Disposer.register(view, Disposable { finish(null) })
  }

  private companion object {
    val LOG = logger<UsageViewRenamePreview>()

    /** The offset of an LSP position. LSP and Java both count UTF-16 code units. */
    fun offset(document: Document, position: Position): Int {
      if (document.lineCount == 0) return 0
      val line = position.line.coerceIn(0, document.lineCount - 1)
      val start = document.getLineStartOffset(line)
      return (start + position.character).coerceAtMost(document.getLineEndOffset(line))
    }
  }
}
