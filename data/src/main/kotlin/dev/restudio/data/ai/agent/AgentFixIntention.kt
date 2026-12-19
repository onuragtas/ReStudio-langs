package dev.restudio.data.ai.agent

import com.intellij.codeInsight.daemon.impl.DaemonCodeAnalyzerEx
import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.LowPriorityAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiFile
import dev.restudio.data.DataBundle
import dev.restudio.data.ai.AiSettings

/**
 * Alt+Enter on a line with an error: "Fix with AI Agent". The agent gets the errors of the line and the code around
 * it, and starts the task. The edits still need the approval of the mode.
 */
class AgentFixIntention : IntentionAction, LowPriorityAction {
  override fun getText(): String = DataBundle.message("agent.fix.intention")

  override fun getFamilyName(): String = text

  override fun startInWriteAction(): Boolean = false

  override fun generatePreview(project: Project, editor: Editor, file: PsiFile): IntentionPreviewInfo = IntentionPreviewInfo.EMPTY

  override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?): Boolean {
    if (editor == null || AiSettings.provider !in AgentChat.SUPPORTED) return false
    if (file?.virtualFile?.isInLocalFileSystem != true) return false
    return errors(project, editor.document, editor.caretModel.logicalPosition.line).isNotEmpty()
  }

  override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
    editor ?: return
    val path = file?.virtualFile?.toNioPath() ?: return
    val document = editor.document
    val line = editor.caretModel.logicalPosition.line
    val errors = errors(project, document, line)
    if (errors.isEmpty()) return
    val from = (line - CONTEXT_LINES).coerceAtLeast(0)
    val to = (line + CONTEXT_LINES).coerceAtMost(document.lineCount - 1)
    val code = document.getText(com.intellij.openapi.util.TextRange(document.getLineStartOffset(from), document.getLineEndOffset(to)))
    val task = task(path.fileName.toString(), line + 1, errors)
    AgentSendAction.withPanel(project) { panel ->
      panel.addSelection(path, from + 1, to + 1, code)
      panel.start(task)
    }
  }

  companion object {
    /** The lines before and after the error that the agent gets with the task. */
    const val CONTEXT_LINES = 5

    /** The task text for the errors of one line. */
    fun task(fileName: String, line: Int, errors: List<String>): String =
      "Fix the error in $fileName at line $line:\n" + errors.joinToString("\n") { "- $it" } +
      "\nRead the file first. Change only what the fix needs."

    /** The texts of the errors on [line]. Call it in a read action. */
    fun errors(project: Project, document: Document, line: Int): List<String> {
      if (line < 0 || line >= document.lineCount) return emptyList()
      val result = LinkedHashSet<String>()
      DaemonCodeAnalyzerEx.processHighlights(document, project, HighlightSeverity.ERROR, document.getLineStartOffset(line), document.getLineEndOffset(line)) { info: HighlightInfo ->
        if (info.severity >= HighlightSeverity.ERROR) info.description?.let { result.add(StringUtil.removeHtmlTags(it, true)) }
        true
      }
      return result.toList()
    }
  }
}
