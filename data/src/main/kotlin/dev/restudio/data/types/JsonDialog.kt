package dev.restudio.data.types

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.EditorTextField
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import javax.swing.JComponent

/** Edits a JSON value in more than one line. The OK button works only for valid JSON. */
class JsonDialog(project: Project, private val type: ColumnType, column: String, private val original: String) : DialogWrapper(project) {
  private val formatted = format(original)
  private val editor = EditorTextField(formatted, project, FileTypeManager.getInstance().getFileTypeByExtension("json")).apply {
    setOneLineMode(false)
    addSettingsProvider {
      it.settings.isLineNumbersShown = true
      it.setVerticalScrollbarVisible(true)
      it.setHorizontalScrollbarVisible(true)
    }
    preferredSize = JBUI.size(560, 360)
  }

  init {
    title = DataBundle.message("type.json.title", column)
    init()
    initValidation()
  }

  /** The new text, or the [original] text when the user changed nothing. */
  val text: String get() = if (editor.text == formatted) original else editor.text

  override fun createCenterPanel(): JComponent = editor
  override fun getPreferredFocusedComponent(): JComponent = editor
  override fun getDimensionServiceKey(): String = "ReStudio.JsonDialog"

  override fun doValidate(): ValidationInfo? =
    if (editor.text.isBlank()) null else ValueCheck.error(type, editor.text)?.let { ValidationInfo(it) }

  companion object {
    private val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().serializeNulls().create()

    /** The JSON with line breaks, or the text itself when it is not valid JSON. */
    fun format(text: String): String = if (text.isBlank()) text else runCatching { gson.toJson(JsonParser.parseString(text)) }.getOrDefault(text)
  }
}
