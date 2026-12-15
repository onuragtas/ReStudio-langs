package dev.restudio.gitflow.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NlsSafe
import com.intellij.openapi.vcs.AbstractVcsHelper
import com.intellij.openapi.vcs.VcsException
import com.intellij.openapi.vcs.history.VcsRevisionNumber
import com.intellij.openapi.vcs.merge.MergeDialogCustomizer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import dev.restudio.gitflow.ConflictResolver
import dev.restudio.gitflow.FlowException
import dev.restudio.gitflow.FlowGit
import dev.restudio.gitflow.GitOutput
import dev.restudio.gitflow.GitflowBundle
import git4idea.changes.GitChangeUtils
import git4idea.commands.Git
import git4idea.commands.GitBinaryHandler
import git4idea.commands.GitCommand
import git4idea.commands.GitLineHandler
import git4idea.merge.GitMergeProvider
import git4idea.repo.GitRepository
import java.nio.file.Path

/** Runs the commands with the Git of the IDE, so its settings, its console and its logins apply. */
class IdeGit(val repository: GitRepository) : FlowGit {
  override val root: Path = repository.root.toNioPath()
  override val gitDir: Path = repository.repositoryFiles.configFile.toPath().parent

  override fun run(command: String, vararg args: String): GitOutput {
    val git = COMMANDS[command] ?: error("Unknown command: $command")
    if (command in READS) return read(git, args)
    val result = Git.getInstance().runCommand {
      GitLineHandler(repository.project, repository.root, git).apply {
        addConfigParameters("core.quotepath=false")
        addParameters(*args)
        setSilent(command in QUIET)
        if (command == "fetch" || command == "push") setUrls(repository.remotes.flatMap { it.urls })
      }
    }
    return GitOutput(result.exitCode, result.output.joinToString("\n"), result.errorOutput.joinToString("\n"))
  }

  /** The line handler looks for errors in the text, so a commit message could get lost. These commands give their bytes. */
  private fun read(command: GitCommand, args: Array<out String>): GitOutput = try {
    val handler = GitBinaryHandler(repository.project, repository.root, command)
    handler.setSilent(true)
    handler.addConfigParameters("core.quotepath=false")
    handler.addParameters(*args)
    GitOutput(0, handler.run().decodeToString(), "")
  }
  catch (e: VcsException) {
    GitOutput(1, "", e.message)
  }

  private companion object {
    val READS = setOf("log", "rev-list", "for-each-ref")

    /** The commands that change nothing. The Git console does not show them. */
    val QUIET = setOf("rev-parse", "merge-base", "config", "status", "branch", "ls-files", "diff", "remote", "merge-tree", "tag")
    val COMMANDS = listOf(
      GitCommand.LOG, GitCommand.REV_LIST, GitCommand.FOR_EACH_REF, GitCommand.REV_PARSE, GitCommand.MERGE_BASE, GitCommand.CONFIG, GitCommand.STATUS,
      GitCommand.BRANCH, GitCommand.LS_FILES, GitCommand.DIFF, GitCommand.REMOTE, GitCommand.MERGE_TREE, GitCommand.COMMIT_TREE, GitCommand.TAG,
      GitCommand.CHECKOUT, GitCommand.RESTORE, GitCommand.RESET, GitCommand.REVERT, GitCommand.CHERRY_PICK, GitCommand.COMMIT, GitCommand.MERGE,
      GitCommand.FETCH, GitCommand.PUSH,
    ).associateBy { it.name() }
  }
}

/** Opens the merge dialog of the IDE. */
class IdeConflictResolver(private val project: Project, private val repository: GitRepository) : ConflictResolver {
  override fun resolve(ours: String, theirs: String): Boolean {
    val files = unmerged()
    if (files.isEmpty()) return true
    ApplicationManager.getApplication().invokeAndWait({
      AbstractVcsHelper.getInstance(project).showMergeDialogWithResult(files, GitMergeProvider(project, false), Sides(ours, theirs))
    }, ModalityState.nonModal())
    return unmerged().isEmpty()
  }

  /** The IDE knows only the branch from before the operation, so the titles come from the operation. */
  private class Sides(private val ours: @NlsSafe String, private val theirs: @NlsSafe String) : MergeDialogCustomizer() {
    override fun getMultipleFileMergeDescription(files: Collection<VirtualFile>): String = GitflowBundle.message("conflict.text", ours, theirs)
    override fun getColumnNames(): List<String> = listOf(ours, theirs)
    override fun getLeftPanelTitle(file: VirtualFile): String = ours
    override fun getCenterPanelTitle(file: VirtualFile): String = GitflowBundle.message("conflict.result")
    override fun getRightPanelTitle(file: VirtualFile, revisionNumber: VcsRevisionNumber?): String = theirs
  }

  private fun unmerged() = try {
    GitChangeUtils.getUnmergedFiles(repository).mapNotNull { LocalFileSystem.getInstance().refreshAndFindFileByPath(it.path) }
  }
  catch (e: VcsException) {
    throw FlowException(e.message)
  }
}
