package dev.restudio.data.ai.agent

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.project.DumbAwareAction
import dev.restudio.data.ai.AiSettings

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
