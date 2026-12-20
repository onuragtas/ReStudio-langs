package dev.restudio.data.ai.agent

import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.ExecutionConsole
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.ExecutionDataKeys
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.terminal.TerminalExecutionConsole
import dev.restudio.data.DataBundle

/**
 * "Send to AI Agent" in the editor, in the Project view and in a console. In the editor it sends the selected code, or
 * the file when nothing is selected. In the Project view it attaches the selected files and folders. In a console, for
 * example the output of a run, it sends the selected text, or the last lines when nothing is selected. The console of
 * the terminal has a fixed context menu, so the action is also in the "More" menu of the run tab.
 */
class AgentSendAction : DumbAwareAction() {
  override fun getActionUpdateThread() = ActionUpdateThread.BGT

  override fun update(e: AnActionEvent) {
    val editor = e.getData(CommonDataKeys.EDITOR)
    val files = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)
    e.presentation.isEnabledAndVisible = e.project != null &&
      ((editor != null && e.getData(CommonDataKeys.VIRTUAL_FILE)?.isInLocalFileSystem == true) || console(e) != null ||
       files?.any { it.isInLocalFileSystem } == true)
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    val editor = e.getData(CommonDataKeys.EDITOR)
    val file = e.getData(CommonDataKeys.VIRTUAL_FILE)?.takeIf { it.isInLocalFileSystem }
    val console = if (file == null) console(e) else null
    if (console != null) {
      // A console with an editor, or a console of the terminal (for example a shell script run).
      val consoleEditor = editor ?: (console as? ConsoleViewImpl)?.editor
      val text = when {
        consoleEditor != null -> consoleText(consoleEditor.selectionModel.selectedText, consoleEditor.document.text)
        console is TerminalExecutionConsole -> consoleText(console.terminalWidget.selectedText, console.terminalWidget.text)
        else -> ""
      }
      if (text.isBlank()) return
      val source = e.getData(ExecutionDataKeys.RUN_CONTENT_DESCRIPTOR)?.displayName?.takeIf { it.isNotBlank() }
      withPanel(project) { it.addText(if (source != null) DataBundle.message("agent.console.named", source) else DataBundle.message("agent.console"), text) }
      return
    }
    if (editor != null && file != null) {
      val path = file.toNioPath()
      val selection = editor.selectionModel
      if (selection.hasSelection()) {
        val document = editor.document
        val from = document.getLineNumber(selection.selectionStart) + 1
        val to = document.getLineNumber((selection.selectionEnd - 1).coerceAtLeast(selection.selectionStart)) + 1
        val text = selection.selectedText.orEmpty()
        withPanel(project) { it.addSelection(path, from, to, text) }
      }
      else withPanel(project) { it.attach(path) }
      return
    }
    val paths = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)?.filter { it.isInLocalFileSystem }?.map { it.toNioPath() }.orEmpty()
    if (paths.isNotEmpty()) withPanel(project) { panel -> paths.forEach(panel::attach) }
  }

  companion object {
    const val TOOL_WINDOW = "AI Agent"

    /** The console of the event: the console under the mouse, or the console of the selected run. */
    private fun console(e: AnActionEvent): ExecutionConsole? =
      e.getData(ExecutionDataKeys.CONSOLE_VIEW) ?: e.getData(ExecutionDataKeys.RUN_CONTENT_DESCRIPTOR)?.executionConsole
        ?.takeIf { it is ConsoleViewImpl || it is TerminalExecutionConsole }

    /** The last lines of a console that the agent gets when nothing is selected. */
    const val CONSOLE_LINES = 200

    /** The most characters of a console text. The agent gets the end of a longer text. */
    const val CONSOLE_CHARS = 20_000

    /** The selected text, or the last [CONSOLE_LINES] lines of [all]. Both are cut to the last [CONSOLE_CHARS]. */
    fun consoleText(selected: String?, all: String): String {
      val text = if (!selected.isNullOrBlank()) selected else all.trimEnd().lines().takeLast(CONSOLE_LINES).joinToString("\n")
      return if (text.length <= CONSOLE_CHARS) text.trimEnd() else text.substring(text.length - CONSOLE_CHARS).substringAfter('\n').trimEnd()
    }

    /** Opens the tool window and gives its panel to [block]. */
    fun withPanel(project: Project, block: (AgentPanel) -> Unit) {
      val window = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW) ?: return
      window.activate {
        val panel = window.contentManager.contents.firstNotNullOfOrNull { it.component as? AgentPanel } ?: return@activate
        block(panel)
        panel.focusInput()
      }
    }
  }
}
