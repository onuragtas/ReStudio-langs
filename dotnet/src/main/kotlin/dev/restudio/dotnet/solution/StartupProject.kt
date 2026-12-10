package dev.restudio.dotnet.solution

import com.intellij.execution.RunManager
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.restudio.dotnet.run.DotnetRunConfiguration
import java.nio.file.Path

/**
 * Keeps the startup project of each solution. The workspace file of the IDE project holds it, so it is not shared in VCS.
 *
 * The key is the solution file. When the directory has projects but no solution, the key is the directory.
 * A new .NET run configuration runs the startup project by default.
 */
@Service(Service.Level.PROJECT)
@State(name = "ReStudioDotnetStartupProject", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class StartupProject(private val project: Project) : SimplePersistentStateComponent<StartupProject.Options>(Options()) {
  class Options : BaseState() {
    /** Solution file (or directory) to project file. */
    var projects: MutableMap<String, String> by map()
  }

  /** The startup project of [solution], or `null` when the user did not set one. */
  fun get(solution: Path): Path? = state.projects[solution.toString()]?.let { Path.of(it) }

  /** Makes [file] the startup project of [solution]. */
  fun set(solution: Path, file: Path) {
    if (state.projects[solution.toString()] == file.toString()) return
    state.projects[solution.toString()] = file.toString()
    state.intIncrementModificationCount()
    SolutionModel.getInstance(project).refreshView()
  }

  /**
   * The startup project of the current solution. It must be a project of the solution.
   * The result is `null` while the Solution view loads, or when the user did not set one.
   */
  fun current(): Path? {
    val snapshot = SolutionModel.getInstance(project).snapshot() ?: return null
    return get(key(snapshot))?.takeIf { it in snapshot.projects }
  }

  /** Makes [file] the startup project of the current solution. It does nothing while the Solution view loads. */
  fun setCurrent(file: Path) {
    val snapshot = SolutionModel.getInstance(project).snapshot() ?: return
    set(key(snapshot), file)
  }

  companion object {
    fun getInstance(project: Project): StartupProject = project.service()

    /** The key of the solution of [snapshot]. */
    fun key(snapshot: SolutionSnapshot): Path = snapshot.file ?: snapshot.directory
  }
}

/**
 * `true` when [file] is the startup project.
 *
 * Without a startup project for the solution, the project of the selected .NET run configuration is the startup project.
 */
internal fun isStartupProject(project: Project, file: Path): Boolean {
  StartupProject.getInstance(project).current()?.let { return it == file }
  return (RunManager.getInstance(project).selectedConfiguration?.configuration as? DotnetRunConfiguration)?.projectFile == file.toString()
}
