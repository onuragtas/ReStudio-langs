package dev.restudio.gitflow.ui

import com.intellij.dvcs.repo.VcsRepositoryManager
import com.intellij.dvcs.repo.VcsRepositoryMappingListener
import com.intellij.ide.DataManager
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.openapi.wm.impl.status.widget.StatusBarWidgetsManager
import dev.restudio.gitflow.BranchKind
import dev.restudio.gitflow.FlowConfig
import dev.restudio.gitflow.GitflowBundle
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryChangeListener
import git4idea.repo.GitRepositoryManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/** The widget is only for a project with a Git repository. */
class FlowStatusWidgetFactory : StatusBarWidgetFactory {
  override fun getId(): String = FlowStatusWidget.ID

  override fun getDisplayName(): String = GitflowBundle.message("group.ReStudio.Gitflow.text")

  override fun isAvailable(project: Project): Boolean = GitRepositoryManager.getInstance(project).repositories.isNotEmpty()

  override fun createWidget(project: Project, scope: CoroutineScope): StatusBarWidget = FlowStatusWidget(project, scope)
}

/** The IDE finds the repositories after the start of the project, so the widget appears or goes away later. */
class FlowStatusWidgetUpdater(private val project: Project) : VcsRepositoryMappingListener {
  override fun mappingChanged() = project.service<StatusBarWidgetsManager>().updateWidget(FlowStatusWidgetFactory::class.java)
}

/** Shows `Git Flow`, or the name of the current branch, for example `Git Flow: v1.0.4`. The click opens the Git Flow menu. */
class FlowStatusWidget(private val project: Project, private val scope: CoroutineScope) :
  StatusBarWidget, StatusBarWidget.MultipleTextValuesPresentation {
  private var statusBar: StatusBar? = null

  /** The kind of the current branch, and its name without the prefix. */
  @Volatile
  private var branch: Pair<BranchKind, String>? = null

  override fun ID(): String = ID

  override fun getPresentation(): StatusBarWidget.WidgetPresentation = this

  override fun install(statusBar: StatusBar) {
    this.statusBar = statusBar
    val changes = MutableSharedFlow<Unit>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    changes.tryEmit(Unit)
    val connection = project.messageBus.connect(scope)
    connection.subscribe(GitRepository.GIT_REPO_CHANGE, GitRepositoryChangeListener { changes.tryEmit(Unit) })
    connection.subscribe(VcsRepositoryManager.VCS_REPOSITORY_MAPPING_UPDATED, VcsRepositoryMappingListener { changes.tryEmit(Unit) })
    scope.launch {
      changes.collectLatest {
        val next = runInterruptible(Dispatchers.IO) { GitRepositoryManager.getInstance(project).repositories.firstNotNullOfOrNull(::readBranch) }
        if (next == branch) return@collectLatest
        branch = next
        withContext(Dispatchers.EDT) { statusBar.updateWidget(ID) }
      }
    }
  }

  override fun dispose() {
    statusBar = null
  }

  private fun readBranch(repository: GitRepository): Pair<BranchKind, String>? {
    val branch = repository.currentBranchName ?: return null
    return FlowConfig.load(IdeGit(repository))?.kind(branch)
  }

  override fun getSelectedValue(): String =
    branch?.let { GitflowBundle.message("widget.hotfix", it.second) } ?: GitflowBundle.message("group.ReStudio.Gitflow.text")

  override fun getTooltipText(): String =
    branch?.let { GitflowBundle.message("widget.tooltip.hotfix", it.second, it.first.id) } ?: GitflowBundle.message("widget.tooltip")

  override fun getPopup(): JBPopup {
    // The context of the window has the open file, and the actions work in the repository of that file.
    val context = statusBar?.component?.let { DataManager.getInstance().getDataContext(it) } ?: SimpleDataContext.getProjectContext(project)
    return JBPopupFactory.getInstance().createActionGroupPopup(
      GitflowBundle.message("group.ReStudio.Gitflow.text"), ActionManager.getInstance().getAction("ReStudio.Gitflow") as ActionGroup, context,
      JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, true,
    )
  }

  companion object {
    const val ID: String = "dev.restudio.gitflow.Status"
  }
}
