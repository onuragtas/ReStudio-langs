package dev.restudio.data.value

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JPanel

/**
 * Shows the bytes of one value in a [ValueFormat], with an editor. The format box changes the view; the format of the
 * bytes does not change. Save turns the text back into bytes with the format and gives them to [onSave].
 *
 * A format that cannot read the bytes shows the reason, and the bytes stay as they are.
 */
class ValueViewer(private val project: Project, parent: Disposable) : JPanel(BorderLayout()), Disposable {
  private val document = EditorFactory.getInstance().createDocument("")
  private val editor = EditorFactory.getInstance().createEditor(document, project) as EditorEx
  private val formatBox = ComboBox(DefaultComboBoxModel(ValueFormat.entries.toTypedArray()))
  private val save = JButton(DataBundle.message("value.save"))
  private val status = JBLabel()
  private var bytes = ByteArray(0)
  private var editable = false
  private var canSave = false

  /** The text that [render] put into the editor. Save is on only when the text differs from it. */
  private var renderedText = ""

  /** Shows that the format cannot change the value, in place of the Save button. */
  private val readOnly = JBLabel(DataBundle.message("value.readonly")).apply { foreground = JBColor.GRAY }

  /** True when the panel shows a text that is not saved. */
  val hasChanges: Boolean get() = parent != null && save.isVisible && save.isEnabled

  /** Asks before an action that replaces a text that is not saved. */
  fun mayDiscard(title: String): Boolean =
    !hasChanges || Messages.showYesNoDialog(project, DataBundle.message("value.discard"), title, null) == Messages.YES

  /** Called with the new bytes on Save. It runs on the EDT; a long write starts its own background job. */
  var onSave: ((ByteArray) -> Unit)? = null

  init {
    com.intellij.openapi.util.Disposer.register(parent, this)
    editor.settings.apply {
      isLineNumbersShown = true
      isFoldingOutlineShown = true
      isUseSoftWraps = true
    }
    formatBox.addActionListener { render() }
    save.addActionListener { saveText() }
    // The message has its own line under the bar, so a long text does not go under the editor.
    status.border = JBUI.Borders.empty(0, 8, 4, 8)
    status.isVisible = false
    val bar = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
      border = JBUI.Borders.empty(4, 4)
      add(JBLabel(DataBundle.message("value.format")))
      add(formatBox)
      add(save)
      add(readOnly)
    }
    val north = JPanel(BorderLayout()).apply {
      add(bar, BorderLayout.NORTH)
      add(status, BorderLayout.SOUTH)
    }
    document.addDocumentListener(object : com.intellij.openapi.editor.event.DocumentListener {
      override fun documentChanged(event: com.intellij.openapi.editor.event.DocumentEvent) {
        save.isEnabled = canSave && document.text != renderedText
      }
    }, this)
    add(north, BorderLayout.NORTH)
    add(editor.component, BorderLayout.CENTER)
    show(null, false)
  }

  /** Shows [value]; null clears the viewer. [canEdit] is false for a value that the source cannot change. */
  fun show(value: ByteArray?, canEdit: Boolean) {
    bytes = value ?: ByteArray(0)
    editable = value != null && canEdit
    formatBox.isEnabled = value != null
    formatBox.selectedItem = if (value == null) ValueFormat.TEXT else ValueFormats.detect(bytes)
    render()
  }

  private fun render() {
    val format = formatBox.item ?: ValueFormat.TEXT
    val text = try {
      message(null)
      ValueFormats.show(bytes, format)
    }
    catch (e: IllegalArgumentException) {
      message(e.message, error = true)
      ValueFormats.hexDump(bytes)
    }
    val fileType = when (format) {
      ValueFormat.TEXT, ValueFormat.HEX, ValueFormat.BASE64 -> PlainTextFileType.INSTANCE
      else -> FileTypeManager.getInstance().getFileTypeByExtension("json").takeUnless { it.isBinary } ?: PlainTextFileType.INSTANCE
    }
    editor.highlighter = EditorHighlighterFactory.getInstance().createEditorHighlighter(project, fileType)
    renderedText = text.replace("\r\n", "\n")
    canSave = editable && format.editable && !status.isVisible
    runWriteAction { document.setText(renderedText) }
    editor.isViewer = !canSave
    // Save shows only where the value can change; a read-only format shows a badge in its place.
    save.isVisible = editable && format.editable
    save.isEnabled = false
    readOnly.isVisible = editable && !format.editable
    if (readOnly.isVisible) readOnly.toolTipText = DataBundle.message("value.readonly.format")
  }

  /** Saves the changed text, as the Save button does. Gives false when the text does not fit the format. */
  fun saveChanges(): Boolean {
    if (hasChanges) saveText()
    return !hasChanges
  }

  private fun saveText() {
    val format = formatBox.item ?: return
    val newBytes = try {
      ValueFormats.parse(document.text, format)
    }
    catch (e: IllegalArgumentException) {
      message(e.message, error = true)
      return
    }
    bytes = newBytes
    message(DataBundle.message("value.saving"))
    onSave?.invoke(newBytes)
  }

  /** Shows the result of a save. */
  fun saved(error: String?) {
    message(error ?: DataBundle.message("value.saved"), error = error != null)
    if (error == null) {
      renderedText = document.text
      save.isEnabled = false
    }
  }

  /** Shows [text] on the message line, red for an error; null hides the line. */
  private fun message(text: String?, error: Boolean = false) {
    status.text = text.orEmpty()
    status.foreground = if (error) JBColor.RED else JBColor.GRAY
    status.isVisible = text != null
    revalidate()
  }

  override fun dispose() {
    EditorFactory.getInstance().releaseEditor(editor)
  }
}
