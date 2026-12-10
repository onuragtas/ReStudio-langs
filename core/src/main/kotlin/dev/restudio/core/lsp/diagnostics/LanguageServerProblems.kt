package dev.restudio.core.lsp.diagnostics

import com.intellij.analysis.problemsView.FileProblem
import com.intellij.analysis.problemsView.ProblemsCollector
import com.intellij.analysis.problemsView.ProblemsProvider
import com.intellij.codeHighlighting.HighlightDisplayLevel
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.problems.WolfTheProblemSolver
import com.intellij.util.concurrency.SequentialTaskExecutor
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.jetbrains.annotations.TestOnly
import java.util.concurrent.TimeUnit
import javax.swing.Icon

/**
 * Shows the errors and warnings of the language servers for the files that no editor shows. They go to the
 * "Project Errors" tab of the Problems tool window. The project view marks a file with an error.
 *
 * LSP4IJ 0.21 keeps the diagnostics of a closed file, but it gives the platform only the mark "this file has errors"
 * (`WolfTheProblemSolver`). It does not send `workspace/diagnostic`. [DiagnosticsBridge] collects the diagnostics and
 * gives them to this service.
 *
 * When an editor opens the file, the service removes its problems: the highlighting of the editor shows them. When the
 * editor closes, the service shows the last diagnostics again. The service ignores the information and hint severities,
 * and the files that are not in the content of the project.
 */
@Service(Service.Level.PROJECT)
class LanguageServerProblems(override val project: Project) : ProblemsProvider {
  private data class Key(val serverId: String, val file: VirtualFile)

  private val executor = SequentialTaskExecutor.createSequentialApplicationPoolExecutor("ReStudio language server problems")
  private val latest = HashMap<Key, Set<LanguageServerProblem>>()
  private val shown = HashMap<Key, Set<LanguageServerProblem>>()
  private val marked = HashSet<Key>()

  init {
    project.messageBus.connect(this).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
      override fun fileOpened(source: FileEditorManager, file: VirtualFile) = refreshLater(file)
      override fun fileClosed(source: FileEditorManager, file: VirtualFile) = refreshLater(file)
    })
  }

  /** Sets the diagnostics of the server [serverId] for [file]. An empty list removes the problems of the file. */
  fun update(serverId: String, serverName: String, file: VirtualFile, diagnostics: List<Diagnostic>) {
    val problems = diagnostics.mapNotNullTo(LinkedHashSet()) { problemOf(serverName, file, it) }
    execute {
      val key = Key(serverId, file)
      if (problems.isEmpty()) latest.remove(key) else latest[key] = problems
      refresh(key)
    }
  }

  /** Removes all the problems of the server [serverId], for example when it stops. */
  fun clear(serverId: String) = execute {
    val keys = (latest.keys + shown.keys + marked).filter { it.serverId == serverId }.toSet()
    for (key in keys) {
      latest.remove(key)
      refresh(key)
    }
  }

  /** The problems that the Problems tool window shows for [file] now. */
  @TestOnly
  fun shownProblems(file: VirtualFile): Set<LanguageServerProblem> =
    submit { shown.filterKeys { it.file == file }.values.flatten().toSet() }

  /** Waits until the service has applied all the changes. */
  @TestOnly
  fun flush() {
    submit { }
  }

  override fun dispose() {
    // The problems collector of the project goes away with the project.
  }

  private fun refreshLater(file: VirtualFile) = execute {
    for (key in (latest.keys + shown.keys).filter { it.file == file }.toSet()) refresh(key)
  }

  private fun refresh(key: Key) {
    if (project.isDisposed) return
    val visible = key.file.isValid && !FileEditorManager.getInstance(project).isFileOpen(key.file) && isInProject(key.file)
    val target = if (visible) latest[key].orEmpty() else emptySet()
    val before = shown[key].orEmpty()
    if (target.isEmpty()) shown.remove(key) else shown[key] = target
    val collector = ProblemsCollector.getInstance(project)
    for (problem in before - target) collector.problemDisappeared(problem)
    for (problem in target - before) collector.problemAppeared(problem)

    val error = target.any { it.error }
    if (error == key in marked || !key.file.isValid) return
    val wolf = WolfTheProblemSolver.getInstance(project)
    if (error) {
      marked += key
      wolf.reportProblemsFromExternalSource(key.file, key)
    }
    else {
      marked -= key
      wolf.clearProblemsFromExternalSource(key.file, key)
    }
  }

  /** csharp-ls also reports the files of the NuGet packages (LSP probe, case csharp-ls-closed). Only the project files count. */
  private fun isInProject(file: VirtualFile): Boolean =
    runReadActionBlocking { !project.isDisposed && ProjectFileIndex.getInstance(project).isInContent(file) }

  private fun problemOf(serverName: String, file: VirtualFile, diagnostic: Diagnostic): LanguageServerProblem? {
    val error = when (diagnostic.severity) {
      null, DiagnosticSeverity.Error -> true
      DiagnosticSeverity.Warning -> false
      else -> return null
    }
    val message = messageOf(diagnostic)
    val start = diagnostic.range?.start
    val code = diagnostic.code?.let { if (it.isLeft) it.left else it.right?.toString() }
    val origin = listOfNotNull(diagnostic.source, code).joinToString(" ")
    return LanguageServerProblem(
      provider = this,
      file = file,
      line = start?.line ?: -1,
      column = start?.character ?: -1,
      text = message.lineSequence().first(),
      description = if (origin.isEmpty()) "$serverName: $message" else "$serverName ($origin): $message",
      error = error,
    )
  }

  private fun execute(task: () -> Unit) {
    executor.execute { if (!project.isDisposed) task() }
  }

  private fun <T> submit(task: () -> T): T = executor.submit<T> { task() }.get(WAIT_SECONDS, TimeUnit.SECONDS)

  companion object {
    private const val WAIT_SECONDS = 30L

    fun getInstance(project: Project): LanguageServerProblems = project.service()

    private fun messageOf(diagnostic: Diagnostic): String {
      val message = diagnostic.message ?: return ""
      return if (message.isLeft) message.left.orEmpty() else message.right?.value.orEmpty()
    }
  }
}

/** One error or warning of a language server in a file that no editor shows. [line] and [column] are zero-based. */
data class LanguageServerProblem(
  override val provider: ProblemsProvider,
  override val file: VirtualFile,
  override val line: Int,
  override val column: Int,
  override val text: String,
  override val description: String,
  val error: Boolean,
) : FileProblem {
  override val icon: Icon
    get() = if (error) HighlightDisplayLevel.ERROR.icon else HighlightDisplayLevel.WARNING.icon
}
