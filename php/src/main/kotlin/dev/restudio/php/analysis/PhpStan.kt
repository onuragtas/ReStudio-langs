package dev.restudio.php.analysis

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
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
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.problems.WolfTheProblemSolver
import com.intellij.psi.PsiManager
import com.intellij.util.EnvironmentUtil
import dev.restudio.core.sdk.SdkTools
import dev.restudio.core.sdk.install.ToolInstaller
import dev.restudio.php.PhpBundle
import dev.restudio.php.docker.PhpDocker
import dev.restudio.php.project.ComposerAutoload
import dev.restudio.php.sdk.PhpSdk
import dev.restudio.php.sdk.PhpTools
import dev.restudio.php.settings.PhpSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.annotations.Nls
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * Runs PHPStan and keeps its errors for [PhpStanAnnotator] and the Problems tool window.
 *
 * A save of a PHP file starts a run on the saved files of the same Composer root ([schedule]). Tools > Run PHPStan
 * starts a run on the full project ([analyseProject]). The run uses `vendor/bin/phpstan` of the project, else the
 * pinned PHAR ([PhpTools.PHPSTAN]), which installs without a question. The run reads the configuration of the
 * project (`phpstan.neon` or `phpstan.neon.dist`). Without a configuration it uses the level of [PhpSettings].
 *
 * When the project settings name a Docker container ([PhpDocker]), PHPStan runs in that container with `docker exec`.
 * The PHAR is copied into the container first. The container paths in the output change back to the host paths.
 *
 * PHPStan reads the files on the disk. Thus the errors of a file apply only to the document text at the time of the
 * run. A change of the document hides them until the next run.
 */
@Service(Service.Level.PROJECT)
class PhpStan(private val project: Project, private val scope: CoroutineScope) {
  /** The errors of a file and the modification stamp of its document at the time of the run. */
  data class FileProblems(val stamp: Long, val problems: List<PhpStanProblem>)

  /** How a run starts in one Composer root. [paths] of the run are relative to the root. */
  private class Setup(val tool: List<String>, val workingDirectory: Path, val configuration: String?, val docker: Boolean)

  private val results = ConcurrentHashMap<String, FileProblems>()
  private val pending = ConcurrentHashMap<String, MutableSet<String>>()
  private val saveJobs = ConcurrentHashMap<String, Job>()
  private val locks = ConcurrentHashMap<String, Mutex>()
  private val copiedPhars = ConcurrentHashMap.newKeySet<String>()

  @Volatile
  private var lastError: String? = null

  /** Returns the errors of [file] when they apply to the current text of the document with [stamp]. */
  fun problems(file: VirtualFile, stamp: Long): List<PhpStanProblem> {
    val result = results[file.path] ?: return emptyList()
    return if (result.stamp == stamp) result.problems else emptyList()
  }

  /** Removes all the errors and updates the open files. */
  fun clear() {
    val paths = results.keys.toList()
    results.clear()
    scope.launch { publish(paths) }
  }

  /** Starts a run on [file] some time after the save, when the settings allow it. More saves in that time join the run. */
  fun schedule(file: VirtualFile) {
    if (!isAnalysable(file) || !PhpSettings.getInstance().phpstanOnSave) return
    val root = rootOf(file) ?: return
    val relative = VfsUtilCore.getRelativePath(file, root) ?: return
    pending.computeIfAbsent(root.path) { ConcurrentHashMap.newKeySet() } += relative
    saveJobs.remove(root.path)?.cancel()
    saveJobs[root.path] = scope.launch {
      delay(SAVE_DELAY_MS)
      lock(root).withLock { runPending(root) }
    }
  }

  /** Starts a run on all the Composer roots of the project, with a progress indicator and a result notification. */
  fun analyseProject() {
    scope.launch {
      val roots = readAction { projectRoots() }
      if (roots.isEmpty()) {
        notify(PhpBundle.message("phpstan.no.root"), NotificationType.WARNING)
        return@launch
      }
      withBackgroundProgress(project, PhpBundle.message("phpstan.progress")) {
        for (root in roots) lock(root).withLock { analyse(root, null, true) }
      }
    }
  }

  private suspend fun runPending(root: VirtualFile) {
    val files = pending.remove(root.path)?.toSortedSet()?.toList() ?: return
    var done = false
    try {
      done = analyse(root, files, false)
    }
    finally {
      // A stopped run or a tool that installs now keeps the files for the next run.
      if (!done) pending.computeIfAbsent(root.path) { ConcurrentHashMap.newKeySet() } += files
    }
  }

  /**
   * Runs PHPStan on [files] of [root], or on the full root when [files] is `null`. Returns `false` when the run did
   * not occur, for example because a tool installs now. The install starts the run again.
   */
  private suspend fun analyse(root: VirtualFile, files: List<String>?, onDemand: Boolean): Boolean {
    val setup = setup(root, onDemand) ?: return false
    val paths = files ?: if (setup.configuration != null) emptyList() else defaultPaths(root)
    if (paths.isEmpty() && setup.configuration == null) {
      if (onDemand) notify(PhpBundle.message("phpstan.no.paths", root.path), NotificationType.WARNING)
      return true
    }
    val command = setup.tool + PhpStanCommand.arguments(setup.configuration, PhpSettings.getInstance().phpstanLevel, paths)
    val commandLine = GeneralCommandLine(command)
      .withWorkingDirectory(setup.workingDirectory)
      .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.NONE)
      .withEnvironment(PhpStanCommand.environment(EnvironmentUtil.getEnvironmentMap(), PhpSdk.environment()))
      .withCharset(StandardCharsets.UTF_8)
    val started = System.nanoTime()
    val handler = CapturingProcessHandler(commandLine)
    val output = try {
      runInterruptible(Dispatchers.IO) { handler.runProcess(if (files == null) PROJECT_TIMEOUT_MS else FILE_TIMEOUT_MS) }
    }
    finally {
      if (!handler.isProcessTerminated) handler.destroyProcess()
    }
    if (output.isCancelled) throw CancellationException()
    val millis = (System.nanoTime() - started) / 1_000_000
    LOG.info("PHPStan ran in $millis ms on ${files?.size ?: "all"} files of ${root.path}, exit code ${output.exitCode}")
    val report = if (output.isTimeout) null else PhpStanReport.parse(output.stdout)
    if (report == null) {
      val reason = output.stderr.ifBlank { output.stdout }.trim().takeLast(800)
      if (setup.docker && "Could not open input file" in reason) copiedPhars.clear()
      reportError(PhpBundle.message("phpstan.failed", reason), onDemand)
      return true
    }
    report.errors.takeIf { it.isNotEmpty() }?.let { reportError(PhpBundle.message("phpstan.failed", it.joinToString("\n").take(800)), onDemand) }
    val target = if (setup.docker) PhpDocker.target(project) else null
    val byHostPath = report.files.mapKeys { (path, _) -> target?.toHost(path) ?: path }
    val analysed = files?.map { "${root.path}/$it" } ?: results.keys.filter { it.startsWith("${root.path}/") }
    show(analysed + byHostPath.keys, byHostPath)
    if (onDemand) {
      val count = byHostPath.values.sumOf { it.size }
      notify(PhpBundle.message("phpstan.done", count, byHostPath.count { it.value.isNotEmpty() }, millis / 1000.0), NotificationType.INFORMATION)
    }
    return true
  }

  /** Replaces the problems of the files [paths] with the problems in [byPath] and updates the editors. */
  internal suspend fun show(paths: Collection<String>, byPath: Map<String, List<PhpStanProblem>>) = publish(store(paths, byPath))

  /** Stores the errors of [paths]. A path without errors gets an empty list. Returns the stored paths. */
  private suspend fun store(paths: Collection<String>, byPath: Map<String, List<PhpStanProblem>>): List<String> = readAction {
    val stored = mutableListOf<String>()
    val documents = FileDocumentManager.getInstance()
    for (path in paths.distinct()) {
      val file = LocalFileSystem.getInstance().findFileByPath(path) ?: continue
      val document = documents.getCachedDocument(file)
      // The disk text and the document text differ, so the line numbers can be wrong. The next save starts a new run.
      if (document != null && documents.isDocumentUnsaved(document)) continue
      val problems = byPath[path].orEmpty()
      if (problems.isEmpty()) results.remove(path) else results[path] = FileProblems(document?.modificationStamp ?: file.modificationStamp, problems)
      stored += path
    }
    stored
  }

  /** Finds the PHPStan command for [root]. Returns `null` when a tool installs now or when Docker cannot run it. */
  private suspend fun setup(root: VirtualFile, onDemand: Boolean): Setup? {
    val rootPath = Path.of(root.path)
    val configuration = PhpStanCommand.CONFIGURATIONS.firstOrNull { root.findChild(it)?.isDirectory == false }
    val vendor = PhpSdk.vendorBinary(root, "phpstan")
    val rerun = { if (onDemand) analyseProject() else restartPending(root) }
    PhpDocker.target(project)?.let { target ->
      val containerRoot = target.toContainer(root.path) ?: run {
        reportError(PhpBundle.message("phpstan.docker.outside", root.path, target.hostRoot), onDemand)
        return null
      }
      val script = if (vendor != null) "vendor/bin/phpstan" else pharInContainer(target, onDemand, rerun) ?: return null
      return Setup(PhpStanCommand.dockerTool(PhpDocker.docker(), target.container, containerRoot, script), rootPath, configuration, true)
    }
    val php = install(SdkTools.PHP, rerun) ?: return null
    val script = vendor?.let { Path.of(it.path) } ?: install(PhpTools.PHPSTAN, rerun) ?: return null
    return Setup(PhpStanCommand.hostTool(php.toString(), script), rootPath, configuration, false)
  }

  /** Copies the pinned PHAR into the container one time for each IDE session. Returns its container path. */
  private suspend fun pharInContainer(target: dev.restudio.php.docker.PhpDockerTarget, onDemand: Boolean, rerun: () -> Unit): String? {
    val recipe = PhpTools.PHPSTAN.recipe ?: return null
    // A PHPStan on the PATH of this computer can be a shell script, so only the pinned PHAR can go into the container.
    val phar = ToolInstaller.installedPath(PhpTools.PHPSTAN, recipe) ?: run {
      withContext(Dispatchers.EDT) { ToolInstaller.install(project, PhpTools.PHPSTAN) { rerun() } }
      return null
    }
    val inContainer = PhpStanCommand.pharInContainer(recipe.version)
    val key = "${target.container}:$inContainer"
    if (key in copiedPhars) return inContainer
    val error = withContext(Dispatchers.IO) { PhpDocker.copy(target, phar, inContainer) }
    if (error != null) {
      reportError(PhpBundle.message("docker.copy.failed.phpstan", target.container, error), onDemand)
      return null
    }
    copiedPhars += key
    return inContainer
  }

  private suspend fun install(tool: dev.restudio.core.sdk.Tool, rerun: () -> Unit): Path? =
    withContext(Dispatchers.EDT) { ToolInstaller.findOrInstall(project, tool) { rerun() } }

  private fun restartPending(root: VirtualFile) {
    scope.launch { lock(root).withLock { runPending(root) } }
  }

  /** The default paths without a configuration file: the existing `autoload` directories of `composer.json`. */
  private suspend fun defaultPaths(root: VirtualFile): List<String> = readAction {
    val text = root.findChild("composer.json")?.let { VfsUtilCore.loadText(it) } ?: return@readAction emptyList()
    ComposerAutoload.parse(text).sources.filter { root.findFileByRelativePath(it)?.isDirectory == true }
  }

  private fun projectRoots(): List<VirtualFile> {
    val contentRoots = ProjectRootManager.getInstance(project).contentRoots.toList()
    val composerRoots = contentRoots.filter { it.findChild("composer.json") != null }
    return composerRoots.ifEmpty { contentRoots.take(1) }
  }

  /** The nearest Composer root of [file], else the content root of the file. */
  private fun rootOf(file: VirtualFile): VirtualFile? =
    PhpSdk.composerRoot(file) ?: ProjectFileIndex.getInstance(project).getContentRootForFile(file)

  private fun lock(root: VirtualFile): Mutex = locks.computeIfAbsent(root.path) { Mutex() }

  /** Updates the editor highlights and the Problems tool window for [paths]. */
  private suspend fun publish(paths: Collection<String>) {
    val files = withContext(Dispatchers.IO) { paths.mapNotNull { path -> LocalFileSystem.getInstance().findFileByPath(path)?.let { path to it } } }
    // The platform allows this only in the background.
    val wolf = WolfTheProblemSolver.getInstance(project)
    for ((path, file) in files) {
      if (results.containsKey(path)) wolf.reportProblemsFromExternalSource(file, this)
      else wolf.clearProblemsFromExternalSource(file, this)
    }
    withContext(Dispatchers.EDT) {
      val analyzer = DaemonCodeAnalyzer.getInstance(project)
      for ((_, file) in files) {
        val psiFile = PsiManager.getInstance(project).findFile(file) ?: continue
        analyzer.restart(psiFile, this@PhpStan)
      }
    }
  }

  /** Shows an error. A save shows the same error only one time, so that each save does not repeat it. */
  private fun reportError(@Nls message: String, onDemand: Boolean) {
    if (!onDemand && message == lastError) return
    lastError = message
    notify(message, NotificationType.WARNING)
  }

  private fun notify(@Nls content: String, type: NotificationType) {
    NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP).createNotification(content, type).notify(project)
  }

  companion object {
    private val LOG = logger<PhpStan>()
    private const val NOTIFICATION_GROUP = "ReStudio PHP"
    private const val SAVE_DELAY_MS = 400L
    private const val FILE_TIMEOUT_MS = 120_000
    private const val PROJECT_TIMEOUT_MS = 600_000

    fun getInstance(project: Project): PhpStan = project.service()

    /** A PHP file of the project, not in `vendor/`. */
    fun isAnalysable(file: VirtualFile): Boolean = file.extension == "php" && file.isInLocalFileSystem && "/vendor/" !in file.path
  }
}

/** Starts [PhpStan] after each save of a PHP file. */
class PhpStanSaveListener : FileDocumentManagerListener {
  override fun afterDocumentSaved(document: Document) {
    val file = FileDocumentManager.getInstance().getFile(document) ?: return
    if (!PhpStan.isAnalysable(file)) return
    for (project in ProjectManager.getInstance().openProjects) {
      if (project.isDisposed || !ProjectFileIndex.getInstance(project).isInContent(file)) continue
      PhpStan.getInstance(project).schedule(file)
    }
  }
}

/** Tools > Run PHPStan: analyses the full project. */
class RunPhpStanAction : AnAction() {
  override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

  override fun update(e: AnActionEvent) {
    e.presentation.isEnabledAndVisible = e.project != null
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    FileDocumentManager.getInstance().saveAllDocuments()
    PhpStan.getInstance(project).analyseProject()
  }
}
