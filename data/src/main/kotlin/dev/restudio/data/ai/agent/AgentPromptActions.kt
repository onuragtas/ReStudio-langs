package dev.restudio.data.ai.agent

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.vcs.changes.Change
import dev.restudio.data.ai.AiSettings
import java.nio.file.Path

/** The tasks of the "AI Actions" menu of the editor. */
enum class AgentPrompt {
  EXPLAIN, TESTS, DOCS, PROBLEMS, REFACTOR;

  /**
   * The task for the agent. [target] names the code, for example "the selected code in Main.kt (lines 3-9)" or
   * "the file Main.kt".
   */
  fun task(target: String): String = when (this) {
    EXPLAIN -> "Explain $target: what it does, how it works and why. Do not change files."
    TESTS -> "Write unit tests for $target. Find the existing tests first, and use the test framework, the folders and the style " +
             "that the project already uses. Run the new tests when you can."
    DOCS -> "Write documentation comments for $target, in the comment style of the language and of the project. " +
            "Change only the comments."
    PROBLEMS -> "Find bugs and problems in $target. For each problem, give the line, the reason and a fix. Do not change files."
    REFACTOR -> "Refactor $target to make it simpler and clearer. Keep the behavior. Change only this code and the code that uses it."
  }

  companion object {
    /** The [target] text of [task] for a selection of the lines [from] to [to], or for the whole file. */
    fun target(fileName: String, from: Int?, to: Int?): String =
      if (from == null || to == null) "the file $fileName" else "the selected code in $fileName (lines $from-$to)"
  }
}

/** One item of the "AI Actions" menu. It sends the selection, or the file, to the AI Agent with the task of [prompt]. */
abstract class AgentPromptAction(private val prompt: AgentPrompt) : DumbAwareAction() {
  override fun getActionUpdateThread() = ActionUpdateThread.BGT

  override fun update(e: AnActionEvent) {
    e.presentation.isEnabledAndVisible = e.project != null && e.getData(CommonDataKeys.EDITOR) != null &&
      e.getData(CommonDataKeys.VIRTUAL_FILE)?.isInLocalFileSystem == true && AiSettings.provider in AgentChat.SUPPORTED
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    val editor = e.getData(CommonDataKeys.EDITOR) ?: return
    val path = e.getData(CommonDataKeys.VIRTUAL_FILE)?.takeIf { it.isInLocalFileSystem }?.toNioPath() ?: return
    val selection = editor.selectionModel
    val name = path.fileName.toString()
    if (selection.hasSelection()) {
      val document = editor.document
      val from = document.getLineNumber(selection.selectionStart) + 1
      val to = document.getLineNumber((selection.selectionEnd - 1).coerceAtLeast(selection.selectionStart)) + 1
      val text = selection.selectedText.orEmpty()
      AgentSendAction.withPanel(project) { panel ->
        panel.addSelection(path, from, to, text)
        panel.start(prompt.task(AgentPrompt.target(name, from, to)))
      }
    }
    else {
      AgentSendAction.withPanel(project) { panel ->
        panel.attach(path)
        panel.start(prompt.task(AgentPrompt.target(name, null, null)))
      }
    }
  }
}

class AgentExplainAction : AgentPromptAction(AgentPrompt.EXPLAIN)

class AgentWriteTestsAction : AgentPromptAction(AgentPrompt.TESTS)

class AgentWriteDocsAction : AgentPromptAction(AgentPrompt.DOCS)

class AgentFindProblemsAction : AgentPromptAction(AgentPrompt.PROBLEMS)

class AgentRefactorAction : AgentPromptAction(AgentPrompt.REFACTOR)

/**
 * "Review Changes with AI Agent" in the Changes view and in the commit toolbar. The agent reads the selected changes,
 * or all uncommitted changes, with get_changes and reports the problems. It does not change files.
 */
class AgentReviewChangesAction : DumbAwareAction() {
  override fun getActionUpdateThread() = ActionUpdateThread.BGT

  override fun update(e: AnActionEvent) {
    e.presentation.isEnabledAndVisible = e.project != null && AiSettings.provider in AgentChat.SUPPORTED &&
      (e.getData(VcsDataKeys.COMMIT_WORKFLOW_UI) != null || e.getData(VcsDataKeys.CHANGES) != null)
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    val root = project.basePath?.let { Path.of(it) } ?: return
    val workflow = e.getData(VcsDataKeys.COMMIT_WORKFLOW_UI)
    val changes = workflow?.getIncludedChanges()?.takeIf { it.isNotEmpty() } ?: e.getData(VcsDataKeys.CHANGES)?.toList().orEmpty()
    val paths = changes.mapNotNull { path(it) }.filter { it.startsWith(root) }.map { root.relativize(it).toString().replace('\\', '/') }.distinct()
    AgentSendAction.withPanel(project) { it.start(task(paths)) }
  }

  companion object {
    /** The most files that the task names. With more files, the agent reviews all changes. */
    const val MAX_FILES = 30

    /** The review task for the changed files [paths], relative to the project root. No paths means all changes. */
    fun task(paths: List<String>): String {
      val scope = if (paths.isEmpty() || paths.size > MAX_FILES) "the uncommitted changes of the project. Call get_changes once without a path"
      else "the uncommitted changes in " + paths.joinToString(", ") + ". Call get_changes with each path"
      return "Review $scope, and read the changed files where you need more context. Look for bugs, missing error handling, " +
             "security problems and missing tests. For each problem, give the file, the line, the reason and a fix. " +
             "Say when the changes look good. Do not change files."
    }

    private fun path(change: Change): Path? = (change.afterRevision ?: change.beforeRevision)?.file?.ioFile?.toPath()?.toAbsolutePath()?.normalize()
  }
}
