package dev.restudio.go.lint

import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileDocumentManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import dev.restudio.core.sdk.ToolLocator
import dev.restudio.core.sdk.install.ToolInstaller
import dev.restudio.go.GoBundle
import dev.restudio.go.sdk.GoTools
import dev.restudio.go.settings.GoSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * Runs golangci-lint on the package of a saved Go file and keeps the issues for [GolangciLintAnnotator].
 *
 * It runs only when the project root has one of [CONFIG_FILES] and [GoSettings.golangciLintOnSave] is `true`.
 * golangci-lint 2.15.0 sets exit code 3 and writes no report when a linter panics. Then a notification shows the
 * end of the error output.
 * The run occurs in a background coroutine in the directory of the Go module. A new save in the same module stops the
 * earlier run. golangci-lint reads the files on the disk, so the issues of a file apply only to the document text
 * at the time of the run. A change of the document hides them until the next run.
 */
@Service(Service.Level.PROJECT)
class GolangciLint(private val project: Project, private val scope: CoroutineScope) {
  /** The issues of a file and the modification stamp of its document at the time of the run. */
  data class FileIssues(val stamp: Long, val issues: List<Issue>)

  /** One issue. [line] and [column] start at 1. [column] is 0 when golangci-lint gives no column. */
  data class Issue(val linter: String, val text: String, val line: Int, val column: Int, val severity: String)

  private val results = ConcurrentHashMap<String, FileIssues>()
  private val jobs = ConcurrentHashMap<Path, Job>()

  /** Returns the issues of [file] when they apply to the current text of the document with [stamp]. */
  fun issues(file: VirtualFile, stamp: Long): List<Issue> {
    val result = results[file.path] ?: return emptyList()
    return if (result.stamp == stamp) result.issues else emptyList()
  }

  /** Removes all the issues and updates the open files. */
  fun clear() {
    val paths = results.keys.toList()
    results.clear()
    scope.launch { refresh(paths) }
  }

  /** Returns the configuration file in the project root, or `null`. */
  fun configFile(): Path? {
    val base = project.basePath ?: return null
    return CONFIG_FILES.map { Path.of(base, it) }.firstOrNull { Files.isRegularFile(it) }
  }

  /** Starts a run for the package of [file] when the settings and the project allow it. */
  fun schedule(file: VirtualFile) {
    if (file.extension != "go" || !GoSettings.getInstance(project).golangciLintOnSave) return
    val config = configFile() ?: return
    val packageDirectory = file.parent?.toNioPath() ?: return
    val module = moduleOf(packageDirectory) ?: return
    val executable = ToolInstaller.findOrInstall(project, GoTools.GOLANGCI_LINT) { schedule(file) } ?: return
    jobs.remove(module)?.cancel()
    jobs[module] = scope.launch {
      runAndStore(executable, module, packageDirectory, config.parent)
    }
  }

  private suspend fun runAndStore(executable: Path, module: Path, packageDirectory: Path, configDirectory: Path) {
    val started = System.nanoTime()
    val output = run(executable, module, packageDirectory) ?: return
    if (LOG.isDebugEnabled) LOG.debug("golangci-lint ran in ${(System.nanoTime() - started) / 1_000_000} ms for $packageDirectory")
    val issues = try {
      parse(output)
    }
    catch (e: JsonSyntaxException) {
      notifyFailure(e.message ?: output.take(300))
      return
    }
    val byFile = issues.groupBy({ resolve(it.file, module, configDirectory) }, { it.issue })
    val packageFiles = Files.list(packageDirectory).use { stream ->
      stream.filter { it.toString().endsWith(".go") }.map { it.toString() }.toList()
    }
    val changed = mutableListOf<String>()
    readAction {
      for (path in (packageFiles + byFile.keys.filterNotNull()).distinct()) {
        val file = LocalFileSystem.getInstance().findFileByPath(path)
        val document = file?.let { FileDocumentManager.getInstance().getCachedDocument(it) }
        val stamp = when {
          document == null -> -1L
          FileDocumentManager.getInstance().isDocumentUnsaved(document) -> continue
          else -> document.modificationStamp
        }
        results[path] = FileIssues(stamp, byFile[path].orEmpty())
        changed += path
      }
    }
    refresh(changed)
  }

  /**
   * Runs golangci-lint and returns its JSON report, or `null` when the run failed or stopped.
   *
   * The report goes to a temporary file, because golangci-lint can also write text to the standard output.
   */
  private suspend fun run(executable: Path, module: Path, packageDirectory: Path): String? {
    val relative = module.relativize(packageDirectory).toString()
    val report = Files.createTempFile("restudio-golangci-", ".json")
    try {
      val commandLine = GeneralCommandLine(
        executable.toString(), "run", "--output.json.path=$report", "--issues-exit-code=0",
        if (relative.isEmpty()) "." else "./$relative",
      )
        .withWorkingDirectory(module)
        .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
        .withEnvironment("PATH", ToolLocator.childPath())
      val handler = CapturingProcessHandler(commandLine)
      val output = try {
        runInterruptible(Dispatchers.IO) { handler.runProcess(TIMEOUT_MS) }
      }
      finally {
        if (!handler.isProcessTerminated) handler.destroyProcess()
      }
      if (output.isTimeout || output.isCancelled) return null
      if (output.exitCode != 0) {
        notifyFailure(output.stderr.ifBlank { output.stdout }.trim().takeLast(500))
        return null
      }
      return Files.readString(report)
    }
    finally {
      Files.deleteIfExists(report)
    }
  }

  private suspend fun refresh(paths: Collection<String>) {
    withContext(Dispatchers.EDT) {
      if (project.isDisposed) return@withContext
      val analyzer = DaemonCodeAnalyzer.getInstance(project)
      for (path in paths) {
        val file = LocalFileSystem.getInstance().findFileByPath(path) ?: continue
        val psiFile = PsiManager.getInstance(project).findFile(file) ?: continue
        analyzer.restart(psiFile, this@GolangciLint)
      }
    }
  }

  private fun notifyFailure(reason: String) {
    NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
      .createNotification(GoBundle.message("golangci.lint.failed", reason), NotificationType.WARNING)
      .notify(project)
  }

  /** Returns the nearest directory from [directory] up to the project root that has `go.mod`. */
  private fun moduleOf(directory: Path): Path? {
    val root = project.basePath?.let { Path.of(it) } ?: return null
    var current: Path? = directory
    while (current != null && current.startsWith(root)) {
      if (Files.isRegularFile(current.resolve("go.mod"))) return current
      current = current.parent
    }
    return null
  }

  /** An issue with the file name that golangci-lint gives. */
  data class FileIssue(val file: String, val issue: Issue)

  companion object {
    private val LOG = logger<GolangciLint>()
    private const val NOTIFICATION_GROUP = "ReStudio"
    private const val TIMEOUT_MS = 120_000

    /** The names of the golangci-lint configuration file that enable the run. */
    val CONFIG_FILES: List<String> = listOf(".golangci.yml", ".golangci.yaml", ".golangci.toml", ".golangci.json")

    fun getInstance(project: Project): GolangciLint = project.service()

    /**
     * golangci-lint gives a compile error as a `typecheck` issue at line 1 with no column. gopls already shows the
     * compile errors at the correct position, thus the parser ignores these issues.
     */
    private const val TYPECHECK = "typecheck"

    /**
     * Reads the JSON output of golangci-lint v2: `{"Issues": [{"FromLinter", "Text", "Severity", "Pos": {"Filename",
     * "Line", "Column"}}], "Report": {...}}`. The column is a count of UTF-8 bytes.
     */
    fun parse(output: String): List<FileIssue> {
      if (output.isBlank()) return emptyList()
      val json = Gson().fromJson(output, Output::class.java) ?: return emptyList()
      return json.Issues.orEmpty().mapNotNull { issue ->
        if (issue.FromLinter == TYPECHECK) return@mapNotNull null
        val position = issue.Pos ?: return@mapNotNull null
        val file = position.Filename ?: return@mapNotNull null
        FileIssue(file, Issue(issue.FromLinter.orEmpty(), issue.Text.orEmpty(), position.Line, position.Column, issue.Severity.orEmpty()))
      }
    }

    /**
     * Returns the absolute path of [name]. golangci-lint v2 gives a path relative to the configuration file by default
     * (`run.relative-path-mode: cfg`). A configuration can select the working directory or absolute paths.
     */
    fun resolve(name: String, workingDirectory: Path, configDirectory: Path): String? {
      val path = Path.of(name)
      if (path.isAbsolute) return path.normalize().toString()
      return listOf(configDirectory, workingDirectory)
        .map { it.resolve(path).normalize() }
        .firstOrNull { Files.isRegularFile(it) }
        ?.toString()
    }
  }

  @Suppress("PropertyName")
  private class Output(val Issues: List<JsonIssue>?)

  @Suppress("PropertyName")
  private class JsonIssue(val FromLinter: String?, val Text: String?, val Severity: String?, val Pos: JsonPosition?)

  @Suppress("PropertyName")
  private class JsonPosition(val Filename: String?, val Line: Int, val Column: Int)
}

/** Starts [GolangciLint] after each save of a Go file. */
class GolangciLintSaveListener : FileDocumentManagerListener {
  override fun afterDocumentSaved(document: Document) {
    val file = FileDocumentManager.getInstance().getFile(document) ?: return
    if (file.extension != "go" || !file.isInLocalFileSystem) return
    for (project in ProjectManager.getInstance().openProjects) {
      if (project.isDisposed || !ProjectFileIndex.getInstance(project).isInContent(file)) continue
      GolangciLint.getInstance(project).schedule(file)
    }
  }
}
