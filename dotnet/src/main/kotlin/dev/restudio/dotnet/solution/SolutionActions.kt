package dev.restudio.dotnet.solution

import com.intellij.execution.ExecutionException
import com.intellij.execution.RunContentExecutor
import com.intellij.execution.RunManager
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.CheckBoxList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import dev.restudio.dotnet.DotnetBundle
import dev.restudio.dotnet.nuget.NuGetToolWindowFactory
import dev.restudio.dotnet.run.DotnetBuildBeforeRunTaskProvider
import dev.restudio.dotnet.run.DotnetBuildErrorFilter
import dev.restudio.dotnet.run.DotnetRunConfiguration
import dev.restudio.dotnet.run.DotnetRunConfigurationProducer
import dev.restudio.dotnet.run.DotnetRunConfigurationType
import dev.restudio.dotnet.sdk.DotnetCli
import dev.restudio.dotnet.sdk.DotnetSdk
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JComponent

private val PROJECT_EXTENSIONS = setOf("csproj", "fsproj", "vbproj")

/** The solution or the projects that the action works on: from the Solution view, or a selected project or solution file. */
internal fun solutionTargets(e: AnActionEvent): List<SolutionTarget> {
  e.getData(SolutionViewPane.TARGETS)?.takeIf { it.isNotEmpty() }?.let { return it }
  val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return emptyList()
  return when (file.extension?.lowercase()) {
    in PROJECT_EXTENSIONS -> listOf(SolutionTarget.Project(Path.of(file.path)))
    "sln", "slnx" -> listOf(SolutionTarget.Solution(Path.of(file.path)))
    else -> emptyList()
  }
}

private fun singleProject(e: AnActionEvent): Path? = (solutionTargets(e).singleOrNull() as? SolutionTarget.Project)?.file

private fun notify(project: Project, text: String, type: NotificationType) {
  NotificationGroupManager.getInstance().getNotificationGroup(DotnetBuildBeforeRunTaskProvider.NOTIFICATION_GROUP)
    .createNotification(text.replace("&", "&amp;").replace("<", "&lt;").replace("\n", "<br>"), type)
    .notify(project)
}

/** The kinds of build. Rebuild is `dotnet build --no-incremental`. */
enum class DotnetBuildKind(private val verb: String, private val options: List<String>, val titleKey: String) {
  BUILD("build", emptyList(), "solution.build.title"),
  REBUILD("build", listOf("--no-incremental"), "solution.rebuild.title"),
  CLEAN("clean", emptyList(), "solution.clean.title");

  /** The `dotnet` arguments for [file], a solution or a project file. */
  fun arguments(file: Path): List<String> = listOf(verb, file.toString()) + options + "-nologo"

  /** The command line that [dotnet] runs for [file]. The working directory is the directory of [file]. */
  fun commandLine(dotnet: Path, file: Path): GeneralCommandLine =
    GeneralCommandLine(listOf(dotnet.toString()) + arguments(file))
      .withWorkingDirectory(file.parent)
      .withEnvironment(DotnetSdk.environment())
      .withCharset(StandardCharsets.UTF_8)
}

/** Runs a [DotnetBuildKind] for the selected solution or projects, in the Run tool window. */
abstract class DotnetBuildActionBase(private val kind: DotnetBuildKind) : AnAction(), DumbAware {
  override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

  override fun update(e: AnActionEvent) {
    e.presentation.isEnabledAndVisible = e.project != null && solutionTargets(e).isNotEmpty()
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    val files = solutionTargets(e).map { it.file }
    // The tool lookup can install the .NET SDK and starts processes. Do it off the EDT.
    ApplicationManager.getApplication().executeOnPooledThread {
      val dotnet = DotnetSdk.commandOrInstall(project) ?: return@executeOnPooledThread
      for (file in files) start(project, dotnet, file)
    }
  }

  private fun start(project: Project, dotnet: Path, file: Path) {
    val handler = try {
      KillableColoredProcessHandler(kind.commandLine(dotnet, file))
    }
    catch (exception: ExecutionException) {
      return notify(project, exception.message.orEmpty(), NotificationType.ERROR)
    }
    ProcessTerminatedListener.attach(handler)
    handler.addProcessListener(object : ProcessListener {
      override fun processTerminated(event: ProcessEvent) {
        LocalFileSystem.getInstance().refreshNioFiles(listOf(file.parent), true, true) {
          SolutionModel.getInstance(project).refreshView()
        }
      }
    })
    ApplicationManager.getApplication().invokeLater({
      RunContentExecutor(project, handler)
        .withTitle(DotnetBundle.message(kind.titleKey, file.fileName.toString()))
        .withFilter(DotnetBuildErrorFilter(project))
        .withActivateToolWindow(true)
        .withRerun { ApplicationManager.getApplication().executeOnPooledThread { start(project, dotnet, file) } }
        .run()
    }, project.disposed)
  }
}

class DotnetBuildAction : DotnetBuildActionBase(DotnetBuildKind.BUILD)

class DotnetRebuildAction : DotnetBuildActionBase(DotnetBuildKind.REBUILD)

class DotnetCleanAction : DotnetBuildActionBase(DotnetBuildKind.CLEAN)

/**
 * Makes the selected executable project the startup project of the solution ([StartupProject]).
 * It also selects the .NET run configuration of the project, and makes one when it does not exist.
 */
class DotnetSetStartupProjectAction : AnAction(), DumbAware {
  override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

  override fun update(e: AnActionEvent) {
    val project = e.project
    val file = singleProject(e)
    val solutionProject = file?.let { project?.let(SolutionModel::getInstance)?.snapshot()?.projects?.get(it) }
    e.presentation.isVisible = project != null && file != null
    e.presentation.isEnabled = solutionProject?.project?.isExecutable == true && project != null && !isStartupProject(project, file)
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    setStartupProject(project, singleProject(e) ?: return)
  }

  companion object {
    /**
     * Makes [file] the startup project and selects its run configuration. Call it on the EDT.
     * The new run configuration is made in the background, because it finds the tools.
     */
    fun setStartupProject(project: Project, file: Path) {
      val solutionProject = SolutionModel.getInstance(project).snapshot()?.projects?.get(file) ?: return
      StartupProject.getInstance(project).setCurrent(file)
      val runManager = RunManager.getInstance(project)
      val existing = runManager.getConfigurationSettingsList(DotnetRunConfigurationType.getInstance())
        .firstOrNull { (it.configuration as? DotnetRunConfiguration)?.projectFile == file.toString() }
      if (existing != null) {
        runManager.selectedConfiguration = existing
        return
      }
      ApplicationManager.getApplication().executeOnPooledThread {
        val factory = DotnetRunConfigurationType.getInstance().configurationFactories.single()
        val settings = runManager.createConfiguration(solutionProject.name, factory)
        DotnetRunConfigurationProducer.setUp(settings.configuration as DotnetRunConfiguration, solutionProject.project, programFile(solutionProject).toString())
        settings.name = settings.configuration.name
        ApplicationManager.getApplication().invokeLater({
          runManager.addConfiguration(settings)
          runManager.selectedConfiguration = settings
        }, project.disposed)
      }
    }

    /** The file of the entry point for the debug launch: `Program.cs` when it exists, else the project file. */
    internal fun programFile(solutionProject: SolutionProject): Path =
      solutionProject.directory.resolve("Program.cs").takeIf { Files.isRegularFile(it) } ?: solutionProject.file
  }
}

/** Opens the NuGet tool window for the selected project. */
class DotnetManageNuGetAction : AnAction(), DumbAware {
  override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

  override fun update(e: AnActionEvent) {
    e.presentation.isEnabledAndVisible = e.project != null && singleProject(e) != null
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    NuGetToolWindowFactory.show(project, singleProject(e) ?: return)
  }
}

/** Opens the project file in the editor. The Solution view does not show it as a file. */
class DotnetEditProjectFileAction : AnAction(), DumbAware {
  override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

  override fun update(e: AnActionEvent) {
    e.presentation.isEnabledAndVisible = e.project != null && !e.getData(SolutionViewPane.TARGETS).isNullOrEmpty() && singleProject(e) != null
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    val file = LocalFileSystem.getInstance().findFileByNioFile(singleProject(e) ?: return) ?: return
    OpenFileDescriptor(project, file).navigate(true)
  }
}

/**
 * Shows the other projects of the solution with a check box each. A checked box is a `ProjectReference`.
 * The changes run `dotnet add reference` and `dotnet remove reference`.
 */
class DotnetAddProjectReferenceAction : AnAction(), DumbAware {
  override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

  override fun update(e: AnActionEvent) {
    val project = e.project
    val solutionProject = project?.let { singleProject(e)?.let { file -> SolutionModel.getInstance(project).snapshot()?.projects?.get(file) } }
    e.presentation.isVisible = solutionProject != null
    // Until MSBuild evaluates the project, the current references are not known.
    e.presentation.isEnabled = solutionProject?.msbuild != null
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    val file = singleProject(e) ?: return
    val snapshot = SolutionModel.getInstance(project).snapshot() ?: return
    val current = snapshot.projects[file] ?: return
    val existing = current.msbuild?.projectReferences.orEmpty().toSet()
    val candidates = referenceCandidates(snapshot, file)
    val dialog = ProjectReferenceDialog(project, candidates.map { it.file to it.name }, existing)
    if (!dialog.showAndGet()) return
    val selected = dialog.selected()
    val added = selected - existing
    val removed = existing.filter { it in candidates.map(SolutionProject::file) } - selected
    val commands = referenceCommands(file, added, removed)
    if (commands.isEmpty()) return
    object : Task.Backgroundable(project, DotnetBundle.message("solution.reference.progress", current.name), false) {
      override fun run(indicator: ProgressIndicator) {
        changeReferences(project, file, commands)
      }
    }.queue()
  }

  private class ProjectReferenceDialog(project: Project, private val items: List<Pair<Path, String>>, checked: Set<Path>) : DialogWrapper(project) {
    private val list = CheckBoxList<Path>()

    init {
      title = DotnetBundle.message("solution.reference.title")
      for ((file, name) in items) list.addItem(file, name, file in checked)
      init()
    }

    override fun createCenterPanel(): JComponent = JBScrollPane(list).apply { preferredSize = JBUI.size(360, 300) }

    fun selected(): Set<Path> = items.map { it.first }.filter { list.isItemSelected(it) }.toSet()
  }

  companion object {
    /**
     * The projects that [file] can reference, sorted by name. A project that references [file] is not a candidate:
     * that makes a cycle.
     */
    internal fun referenceCandidates(snapshot: SolutionSnapshot, file: Path): List<SolutionProject> =
      snapshot.projects.values.filter { it.file != file && !references(snapshot, it.file, file) }.sortedBy { it.name.lowercase() }

    /** The `dotnet` arguments that add [added] to and remove [removed] from the references of [file]. */
    internal fun referenceCommands(file: Path, added: Collection<Path>, removed: Collection<Path>): List<List<String>> = listOfNotNull(
      added.takeIf { it.isNotEmpty() }?.let { listOf("add", file.toString(), "reference") + it.map(Path::toString) },
      removed.takeIf { it.isNotEmpty() }?.let { listOf("remove", file.toString(), "reference") + it.map(Path::toString) },
    )

    /**
     * Runs [commands] for [file] and evaluates the project again. It blocks, so call it from a background thread.
     * Returns `false` when a command fails or `dotnet` is missing.
     */
    internal fun changeReferences(project: Project, file: Path, commands: List<List<String>>): Boolean {
      DotnetSdk.commandOrInstall(project) ?: return false
      var success = true
      for (arguments in commands) {
        val output = DotnetCli.run(file.parent, arguments)
        if (output == null) {
          notify(project, DotnetBundle.message("dotnet.not.found"), NotificationType.ERROR)
          return false
        }
        if (output.isTimeout || output.exitCode != 0) {
          notify(project, DotnetBundle.message("solution.reference.failed", DotnetCli.errorSummary(output)), NotificationType.ERROR)
          success = false
        }
      }
      LocalFileSystem.getInstance().refreshNioFiles(listOf(file), false, false, null)
      SolutionModel.getInstance(project).evaluateAgain(file)
      return success
    }

    /** `true` when [from] references [to], directly or through other projects. */
    private fun references(snapshot: SolutionSnapshot, from: Path, to: Path, seen: MutableSet<Path> = HashSet()): Boolean {
      if (!seen.add(from)) return false
      val references = snapshot.projects[from]?.msbuild?.projectReferences.orEmpty()
      return to in references || references.any { references(snapshot, it, to, seen) }
    }
  }
}
