package dev.restudio.data.ai

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.RangeMarker
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.model.DataSessions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.swing.JComponent

/** The code that the AI changes, with the code before and after it. [code] is empty for an insert at the caret. */
data class AiEditContext(val fileName: String, val language: String, val before: String, val code: String, val after: String)

/** The prompt and the answer of "Edit Code with AI". */
object AiInlineEdit {
  /** The most characters before the marked code that the AI gets. The cut is at a whole line. */
  const val MAX_BEFORE = 6000

  /** The most characters after the marked code that the AI gets. The cut is at a whole line. */
  const val MAX_AFTER = 3000

  private val FENCE = Regex("""```[^\n]*\n(.*?)(?:\n?```|$)""", RegexOption.DOT_MATCHES_ALL)
  private val THINKING = Regex("""<think>.*?(?:</think>|$)""", RegexOption.DOT_MATCHES_ALL)

  /** The context of the range [start] to [end] of [text]. */
  fun context(fileName: String, language: String, text: String, start: Int, end: Int): AiEditContext {
    var from = (start - MAX_BEFORE).coerceAtLeast(0)
    if (from > 0) from = text.indexOf('\n', from).let { if (it < 0 || it >= start) start else it + 1 }
    var to = (end + MAX_AFTER).coerceAtMost(text.length)
    if (to < text.length) to = text.lastIndexOf('\n', to).let { if (it < end) end else it }
    return AiEditContext(fileName, language, text.substring(from, start), text.substring(start, end), text.substring(end, to))
  }

  fun request(context: AiEditContext, instruction: String): AiRequest {
    val insert = context.code.isEmpty()
    val system = """
      You change code in the editor of an IDE. The user marks a part of a file and tells you what to do.
      Answer with one fenced code block that holds the new code for the marked part, and nothing else.
      Do not repeat the code before or after the marked part. Keep the indentation and the style of the file.
      When the marked part is empty, write the new code that goes at the caret.
    """.trimIndent()
    val user = StringBuilder("The file is ${context.fileName} (${context.language}).\n\n")
    user.append("The code before the marked part:\n").append(fence(context.before)).append("\n\n")
    if (insert) user.append("The marked part is empty: the caret is here.\n\n")
    else user.append("The marked part:\n").append(fence(context.code)).append("\n\n")
    user.append("The code after the marked part:\n").append(fence(context.after)).append("\n\n")
    user.append("The task: ").append(instruction.trim())
    return AiRequest(system, user.toString())
  }

  /**
   * The new code in [answer]. It keeps the indentation, and it removes the empty lines at the start and at the end.
   * When [original] ends with a line break, the new code does too.
   */
  fun result(answer: String, original: String): String {
    val text = answer.replace(THINKING, "")
    val code = FENCE.find(text)?.groupValues?.get(1) ?: text
    val lines = code.lines().dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
    if (lines.isEmpty()) return ""
    val result = lines.joinToString("\n") { it.trimEnd() }
    return if (original.endsWith("\n")) result + "\n" else result
  }

  /** The text of [document] after the change of [range] to [code]. */
  fun preview(document: CharSequence, range: RangeMarker, code: String): String =
    document.substring(0, range.startOffset) + code + document.substring(range.endOffset)

  /**
   * Puts [code] in place of [range] in one undoable command. It returns false and changes nothing when the document
   * changed after [stamp].
   */
  fun apply(project: Project, document: Document, range: RangeMarker, stamp: Long, code: String): Boolean {
    if (!range.isValid || document.modificationStamp != stamp) return false
    WriteCommandAction.runWriteCommandAction(project, DataBundle.message("ai.edit.command"), null, {
      document.replaceString(range.startOffset, range.endOffset, code)
    })
    return true
  }

  private fun fence(text: String): String = "```\n${text.trimEnd('\n')}\n```"
}

/**
 * "Edit Code with AI" in the editor. The user tells the AI what to change in the selected code, or what to write at the
 * caret. The AI answers with the new code, and a diff shows the change before it goes into the file. Undo takes it back.
 */
class AiEditCodeAction : DumbAwareAction(AllIcons.Actions.Lightning) {
  override fun getActionUpdateThread() = ActionUpdateThread.BGT

  override fun update(e: AnActionEvent) {
    val editor = e.getData(CommonDataKeys.EDITOR)
    e.presentation.isEnabledAndVisible = e.project != null && editor != null && editor.document.isWritable && !editor.isViewer
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    val editor = e.getData(CommonDataKeys.EDITOR) ?: return
    val title = DataBundle.message("ai.edit.title")
    if (!AiSettings.enabled) {
      Messages.showInfoMessage(project, DataBundle.message("ai.off"), title)
      return
    }
    val selection = editor.selectionModel
    val prompt = if (selection.hasSelection()) DataBundle.message("ai.edit.prompt.selection") else DataBundle.message("ai.edit.prompt.caret")
    val instruction = Messages.showMultilineInputDialog(project, prompt, title, "", null, null)?.trim()
    if (instruction.isNullOrEmpty()) return
    val document = editor.document
    val start = if (selection.hasSelection()) selection.selectionStart else editor.caretModel.offset
    val end = if (selection.hasSelection()) selection.selectionEnd else start
    val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
    val psi = e.getData(CommonDataKeys.PSI_FILE)
    val context = AiInlineEdit.context(file?.name ?: "untitled", psi?.language?.displayName ?: file?.fileType?.name ?: "text", document.text, start, end)
    val range = document.createRangeMarker(start, end)
    val stamp = document.modificationStamp
    val fileType = file?.fileType ?: psi?.fileType
    DataSessions.getInstance(project).scope.launch {
      try {
        withBackgroundProgress(project, DataBundle.message("ai.edit.progress")) {
          val job = currentCoroutineContext().job
          val answer = withContext(Dispatchers.IO) {
            AiClient.fromSettings().complete(AiInlineEdit.request(context, instruction), { !job.isActive })
          }
          val code = AiInlineEdit.result(answer, context.code)
          withContext(Dispatchers.EDT) {
            if (code.isEmpty()) {
              Messages.showInfoMessage(project, DataBundle.message("ai.edit.empty"), title)
              return@withContext
            }
            if (!range.isValid || document.modificationStamp != stamp) {
              Messages.showInfoMessage(project, DataBundle.message("ai.edit.changed"), title)
              return@withContext
            }
            val dialog = AiEditDiffDialog(project, fileType, document.text, AiInlineEdit.preview(document.charsSequence, range, code))
            if (dialog.showAndGet() && !AiInlineEdit.apply(project, document, range, stamp, code)) {
              Messages.showInfoMessage(project, DataBundle.message("ai.edit.changed"), title)
            }
          }
        }
      }
      catch (e: CancellationException) {
        throw e
      }
      catch (e: Exception) {
        withContext(Dispatchers.EDT) { Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, title) }
      }
      finally {
        range.dispose()
      }
    }
  }
}

/** Shows the change of "Edit Code with AI" as a diff. OK puts the change into the file. */
class AiEditDiffDialog(project: Project, fileType: FileType?, before: String, after: String) : DialogWrapper(project) {
  private val panel = DiffManager.getInstance().createRequestPanel(project, disposable, null).apply {
    val factory = DiffContentFactory.getInstance()
    setRequest(SimpleDiffRequest(
      DataBundle.message("ai.edit.title"),
      factory.create(project, before, fileType),
      factory.create(project, after, fileType),
      DataBundle.message("ai.edit.current"),
      DataBundle.message("ai.edit.proposed"),
    ))
  }

  init {
    title = DataBundle.message("ai.edit.title")
    setOKButtonText(DataBundle.message("ai.edit.apply"))
    init()
  }

  override fun createCenterPanel(): JComponent = panel.component.apply { preferredSize = JBUI.size(900, 560) }

  override fun getPreferredFocusedComponent(): JComponent? = panel.preferredFocusedComponent
}
