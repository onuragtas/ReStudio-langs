package dev.restudio.gitflow.ui

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryManager
import git4idea.branch.GitBranchUtil

/** An action of the Git menu. It works in the repository of the open file. */
abstract class FlowAction : DumbAwareAction() {
  override fun getActionUpdateThread() = ActionUpdateThread.BGT

  override fun update(e: AnActionEvent) {
    val project = e.project
    e.presentation.isVisible = project != null && GitRepositoryManager.getInstance(project).repositories.isNotEmpty()
    e.presentation.isEnabled = e.presentation.isVisible && !FlowRunner.getInstance(project!!).isBusy
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    run(project, GitBranchUtil.guessRepositoryForOperation(project, e.dataContext) ?: return)
  }

  protected abstract fun run(project: Project, repository: GitRepository)
}

class StartHotfixAction : FlowAction() {
  override fun run(project: Project, repository: GitRepository) = FlowOperations(project, repository).startHotfix()
}

class FinishHotfixAction : FlowAction() {
  override fun run(project: Project, repository: GitRepository) = FlowOperations(project, repository).finishHotfix()
}

class GoBackToVersionAction : FlowAction() {
  override fun run(project: Project, repository: GitRepository) = FlowOperations(project, repository).chooseGoBack()
}

class UndoVersionAction : FlowAction() {
  override fun run(project: Project, repository: GitRepository) = FlowOperations(project, repository).chooseUndo()
}

class RedoVersionAction : FlowAction() {
  override fun run(project: Project, repository: GitRepository) = FlowOperations(project, repository).chooseRedo()
}

class UndoTasksAction : FlowAction() {
  override fun run(project: Project, repository: GitRepository) = FlowOperations(project, repository).undoTasks()
}

class ShowVersionsAction : FlowAction() {
  override fun run(project: Project, repository: GitRepository) = FlowOperations.showVersions(project)
}
