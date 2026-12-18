package dev.restudio.data.ai.agent

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager

/**
 * "Send to AI Agent" in the editor and in the Project view. In the editor it sends the selected code, or the file
 * when nothing is selected. In the Project view it attaches the selected files and folders.
 */
class AgentSendAction : DumbAwareAction() {
  override fun getActionUpdateThread() = ActionUpdateThread.BGT

  override fun update(e: AnActionEvent) {
    val editor = e.getData(CommonDataKeys.EDITOR)
    val files = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)
    e.presentation.isEnabledAndVisible = e.project != null &&
      ((editor != null && e.getData(CommonDataKeys.VIRTUAL_FILE)?.isInLocalFileSystem == true) || files?.any { it.isInLocalFileSystem } == true)
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    val editor = e.getData(CommonDataKeys.EDITOR)
    val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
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
