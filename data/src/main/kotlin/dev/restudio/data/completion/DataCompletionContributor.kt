package dev.restudio.data.completion

import com.intellij.codeInsight.AutoPopupController
import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.PrioritizedLookupElement
import com.intellij.codeInsight.editorActions.TypedHandlerDelegate
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.icons.AllIcons
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import dev.restudio.data.api.CompletionModel
import dev.restudio.data.model.DataSessions
import dev.restudio.data.ui.DataConsoleFile
import kotlinx.coroutines.launch
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The completion models of the connections of a project. A model loads once in the background and stays until
 * [invalidate], for example after a refresh or a `CREATE TABLE`.
 */
@Service(Service.Level.PROJECT)
class DataCompletionCache(private val project: Project) {
  private val models = ConcurrentHashMap<String, CompletableFuture<CompletionModel>>()

  /** Starts to load the model of [connectionId], if it is not loaded or loading. */
  fun request(connectionId: String): CompletableFuture<CompletionModel> = models.computeIfAbsent(connectionId) {
    val future = CompletableFuture<CompletionModel>()
    val sessions = DataSessions.getInstance(project)
    sessions.scope.launch {
      val result = runCatching { sessions.use(connectionId) { it.completionModel() } }
      result.onSuccess { future.complete(it) }
      result.onFailure { e ->
        LOG.info("Cannot load the completion model of $connectionId", e)
        models.remove(connectionId, future)
        future.complete(CompletionModel())
      }
    }
    future
  }

  /** The model, or null if it does not load in [timeoutMillis]. The wait stops when the completion is canceled. */
  fun await(connectionId: String, timeoutMillis: Long): CompletionModel? {
    val future = request(connectionId)
    val end = System.currentTimeMillis() + timeoutMillis
    while (System.currentTimeMillis() < end) {
      ProgressManager.checkCanceled()
      try {
        return future.get(50, TimeUnit.MILLISECONDS)
      }
      catch (_: TimeoutException) {
      }
    }
    return null
  }

  fun invalidate(connectionId: String) {
    models.remove(connectionId)
  }

  companion object {
    private val LOG = logger<DataCompletionCache>()

    fun getInstance(project: Project): DataCompletionCache = project.service()
  }
}

/** The completion in a data console. It works for any file type, because the console file has no own language. */
class DataCompletionContributor : CompletionContributor() {
  override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
    val file = parameters.originalFile.virtualFile as? DataConsoleFile ?: return
    val model = DataCompletionCache.getInstance(parameters.position.project).await(file.connectionId, WAIT_MILLIS) ?: return
    val found = ConsoleCompletion.complete(file.extension, model, parameters.editor.document.charsSequence, parameters.offset)
    val set = result.withPrefixMatcher(found.prefix).caseInsensitive()
    for (item in found.items) {
      val builder = LookupElementBuilder.create(item.text)
        .withCaseSensitivity(false)
        .withIcon(icon(item.kind))
        .withTypeText(item.detail)
        .withBoldness(item.kind == ConsoleCompletion.Kind.COLUMN)
      set.addElement(PrioritizedLookupElement.withPriority(builder, priority(item.kind)))
    }
    // The console has its own items. Other contributors, for example word completion, give only noise here.
    result.stopHere()
  }

  private fun icon(kind: ConsoleCompletion.Kind) = when (kind) {
    ConsoleCompletion.Kind.SCHEMA -> AllIcons.Nodes.DataSchema
    ConsoleCompletion.Kind.TABLE, ConsoleCompletion.Kind.VIEW, ConsoleCompletion.Kind.JOIN -> AllIcons.Nodes.DataTables
    ConsoleCompletion.Kind.COLUMN -> AllIcons.Nodes.DataColumn
    ConsoleCompletion.Kind.METHOD -> AllIcons.Nodes.Method
    ConsoleCompletion.Kind.KEYWORD -> null
  }

  private fun priority(kind: ConsoleCompletion.Kind) = when (kind) {
    ConsoleCompletion.Kind.JOIN -> 50.0
    ConsoleCompletion.Kind.COLUMN -> 40.0
    ConsoleCompletion.Kind.TABLE, ConsoleCompletion.Kind.VIEW, ConsoleCompletion.Kind.METHOD -> 30.0
    ConsoleCompletion.Kind.SCHEMA -> 20.0
    ConsoleCompletion.Kind.KEYWORD -> 10.0
  }

  companion object {
    private const val WAIT_MILLIS = 3000L
  }
}

/** Opens the completion popup in a console after `.` and after the first letter of a word. */
class DataConsoleTypedHandler : TypedHandlerDelegate() {
  override fun checkAutoPopup(charTyped: Char, project: Project, editor: Editor, file: PsiFile): Result {
    if (file.virtualFile !is DataConsoleFile) return Result.CONTINUE
    val offset = editor.caretModel.offset
    val previous = if (offset > 0) editor.document.charsSequence[offset - 1] else ' '
    if (charTyped == '.' || charTyped == '$' || (charTyped.isLetter() && !previous.isLetterOrDigit() && previous != '_')) {
      AutoPopupController.getInstance(project).scheduleAutoPopup(editor)
      return Result.STOP
    }
    return Result.CONTINUE
  }
}
