package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.fields.ExtendableTextComponent
import com.intellij.ui.components.fields.ExtendableTextField
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.types.ArrayText
import dev.restudio.data.types.ColumnKind
import dev.restudio.data.types.ColumnType
import dev.restudio.data.types.DateTimePanel
import dev.restudio.data.types.JsonDialog
import dev.restudio.data.types.Temporal
import dev.restudio.data.types.ValueCheck
import java.awt.Component
import java.awt.event.MouseEvent
import java.util.EventObject
import javax.swing.AbstractCellEditor
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent
import javax.swing.JTable
import javax.swing.KeyStroke
import javax.swing.event.DocumentEvent
import javax.swing.table.TableCellEditor
import javax.swing.table.TableModel

/** The cells that a [TypedCellEditor] edits. */
interface TypedCells : TableModel {
  /** The type of a cell, or null when the source does not give one. */
  fun type(row: Int, column: Int): ColumnType?

  /** True for a row that is not in the database yet. Its cells can have a default. */
  fun isInserted(row: Int): Boolean
}

/**
 * Edits a cell by its type: a list for a boolean, a text field with a calendar for a date or a time, and a text field with
 * a dialog for JSON or an array. Each text field shows at once that the text does not fit the type.
 *
 * As in [ResultCellEditor], an empty text keeps the marker of a null or of a default. An empty text in a column that
 * cannot have one, for example a number, is null.
 */
class TypedCellEditor(private val project: Project, private val model: TypedCells) : AbstractCellEditor(), TableCellEditor {
  private val field = ExtendableTextField()
  private val list = ComboBox<String>()
  private var type: ColumnType? = null
  private var marker: String? = null
  private var usesList = false
  private var popup: JBPopup? = null
  private var filling = false

  init {
    field.addActionListener { stopCellEditing() }
    for (key in listOf("alt DOWN", "shift ENTER")) {
      field.registerKeyboardAction({ field.extensions.firstOrNull()?.actionOnClick?.run() }, KeyStroke.getKeyStroke(key), JComponent.WHEN_FOCUSED)
    }
    field.document.addDocumentListener(object : DocumentAdapter() {
      override fun textChanged(e: DocumentEvent) = showError()
    })
    list.putClientProperty("JComboBox.isTableCellEditor", true)
    list.addActionListener { if (!filling) stopCellEditing() }
  }

  override fun isCellEditable(event: EventObject?): Boolean = event !is MouseEvent || event.clickCount >= 2

  override fun getTableCellEditorComponent(table: JTable, value: Any?, isSelected: Boolean, row: Int, column: Int): Component {
    val modelRow = table.convertRowIndexToModel(row)
    val modelColumn = table.convertColumnIndexToModel(column)
    val text = value as? String ?: ResultTableModel.NULL
    val columnType = model.type(modelRow, modelColumn)
    type = columnType
    marker = text.takeIf { it == ResultTableModel.NULL || it == ResultTableModel.DEFAULT }
    field.font = table.font
    list.font = table.font
    usesList = columnType?.kind == ColumnKind.BOOLEAN && (marker != null || ValueCheck.boolean(text) != null)
    if (usesList) {
      fillList(text, model.isInserted(modelRow))
      return list
    }
    field.setExtensions(listOfNotNull(extension(table, modelRow, modelColumn)))
    field.text = if (marker != null) "" else text
    showError()
    if (field.extensions.isNotEmpty()) widen(table, column)
    return field
  }

  /** Makes a narrow column wider, because the button must not cover the end of the text. The editing did not start yet, so this does not stop it. */
  private fun widen(table: JTable, viewColumn: Int) {
    val column = table.columnModel.getColumn(viewColumn)
    val width = (field.getFontMetrics(field.font).stringWidth(field.text) + JBUI.scale(BUTTON_WIDTH)).coerceAtMost(JBUI.scale(MAX_WIDTH))
    if (column.width < width) {
      column.preferredWidth = width
      column.width = width
    }
  }

  private fun fillList(text: String, inserted: Boolean) {
    filling = true
    list.model = DefaultComboBoxModel(listOfNotNull(
      TRUE, FALSE, ResultTableModel.NULL.takeIf { type?.required != true || marker == it }, ResultTableModel.DEFAULT.takeIf { inserted }).toTypedArray())
    list.selectedItem = marker ?: ValueCheck.boolean(text).toString()
    filling = false
  }

  /** The button in the text field that opens the calendar or the JSON dialog. Alt+Down or Shift+Enter does the same. */
  private fun extension(table: JTable, row: Int, column: Int): ExtendableTextComponent.Extension? = when {
    type?.kind?.isTemporal == true ->
      ExtendableTextComponent.Extension.create(AllIcons.Vcs.History, DataBundle.message("type.picker.open")) { openPicker(table, row, column) }
    type?.kind == ColumnKind.JSON ->
      ExtendableTextComponent.Extension.create(AllIcons.General.ExpandComponent, DataBundle.message("type.json.open")) { openJson(table, row, column) }
    // The dialog cannot show an array of arrays. The user edits its text.
    type?.kind == ColumnKind.ARRAY && (field.text.isEmpty() || ArrayText.flat(field.text) != null || marker != null) ->
      ExtendableTextComponent.Extension.create(AllIcons.General.ExpandComponent, DataBundle.message("type.array.open")) { openArray(table, row, column) }
    else -> null
  }

  private fun openPicker(table: JTable, row: Int, column: Int) {
    val kind = type?.kind ?: return
    val panel = DateTimePanel(kind, Temporal.parse(field.text)) { text ->
      popup?.closeOk(null)
      finish(table, row, column, text)
    }
    popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, panel)
      .setRequestFocus(true)
      .setCancelOnClickOutside(true)
      .createPopup()
      .also { it.showUnderneathOf(field) }
  }

  private fun openJson(table: JTable, row: Int, column: Int) {
    val dialog = JsonDialog(project, type ?: return, model.getColumnName(column), field.text)
    if (dialog.showAndGet()) finish(table, row, column, dialog.text)
  }

  private fun openArray(table: JTable, row: Int, column: Int) {
    val elements = if (field.text.isBlank()) emptyList() else ArrayText.flat(field.text) ?: return
    val dialog = ArrayDialog(project, type ?: return, model.getColumnName(column), elements)
    if (dialog.showAndGet()) finish(table, row, column, dialog.text)
  }

  /** Puts [text] into the cell. The table can stop the editing while the popup or the dialog has the focus. */
  private fun finish(table: JTable, row: Int, column: Int, text: String) {
    if (table.isEditing && table.cellEditor === this) {
      field.text = text
      stopCellEditing()
    }
    else {
      model.setValueAt(text.ifEmpty { ResultTableModel.NULL }, row, column)
    }
    table.requestFocusInWindow()
  }

  private fun showError() {
    val error = if (field.text.isEmpty()) null else ValueCheck.error(type, field.text)
    field.putClientProperty("JComponent.outline", if (error == null) null else "error")
    field.toolTipText = error
    field.repaint()
  }

  override fun getCellEditorValue(): Any? {
    if (usesList) {
      return when (val item = list.selectedItem) {
        TRUE -> type?.trueText
        FALSE -> type?.falseText
        else -> item
      }
    }
    val text = field.text
    if (text.isNotEmpty()) return text
    val canBeEmpty = type.let { it == null || it.rule == null && (it.kind == ColumnKind.TEXT || it.kind == ColumnKind.OTHER) }
    return marker ?: if (canBeEmpty) text else ResultTableModel.NULL
  }

  private companion object {
    const val TRUE = "true"
    const val FALSE = "false"
    const val BUTTON_WIDTH = 40
    const val MAX_WIDTH = 320
  }
}

/** Stops a submit while a changed cell does not fit its column. */
object CellErrors {
  /** The text of a dialog: the [hint], the first [errors], and the number of the others. */
  fun text(errors: List<String>, hint: String): String = buildString {
    append(hint).append('\n')
    errors.take(MAX_SHOWN).forEach { append('\n').append(it) }
    if (errors.size > MAX_SHOWN) append('\n').append(DataBundle.message("type.error.more", errors.size - MAX_SHOWN))
  }

  /** Gives true when all the changes are good. Otherwise, it selects the first bad cell and shows the messages. */
  fun check(project: Project, table: JTable, model: ResultTableModel): Boolean {
    val errors = model.errors()
    val first = errors.firstOrNull() ?: return true
    model.showMissing = true
    val row = table.convertRowIndexToView(first.row)
    val column = table.convertColumnIndexToView(first.column)
    if (row >= 0 && column >= 0) {
      table.changeSelection(row, column, false, false)
      table.scrollRectToVisible(table.getCellRect(row, column, true))
    }
    val lines = errors.map { DataBundle.message("type.error.cell", model.getColumnName(it.column), it.row + 1, it.message) }
    Messages.showErrorDialog(project, text(lines, DataBundle.message("type.error.submit")), DataBundle.message("type.error.title"))
    return false
  }

  private const val MAX_SHOWN = 10
}
