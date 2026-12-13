package dev.restudio.data.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.JBColor
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.EditableModel
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.types.ArrayText
import dev.restudio.data.types.ColumnType
import dev.restudio.data.types.ValueCheck
import java.awt.Component
import javax.swing.JComponent
import javax.swing.JTable
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/** Edits an array as a list with one row for each element. The editor of a row fits the type of the elements. */
class ArrayDialog(private val project: Project, type: ColumnType, column: String, elements: List<String?>) : DialogWrapper(project) {
  internal val elements = ArrayElements(type.element, elements)
  internal val table = JBTable(this.elements).apply {
    setDefaultRenderer(Any::class.java, Renderer(this@ArrayDialog.elements))
    setDefaultEditor(Any::class.java, TypedCellEditor(this@ArrayDialog.project, this@ArrayDialog.elements))
    putClientProperty("terminateEditOnFocusLost", true)
    emptyText.text = DataBundle.message("type.array.empty")
    columnModel.getColumn(0).maxWidth = JBUI.scale(INDEX_WIDTH)
  }

  init {
    title = DataBundle.message("type.array.title", column)
    init()
    initValidation()
  }

  /** The array as the text of the cell. */
  val text: String get() = ArrayText.format(elements.values)

  override fun createCenterPanel(): JComponent = ToolbarDecorator.createDecorator(table)
    .setAddAction {
      stopEditing()
      val row = elements.add(table.selectedRow)
      table.changeSelection(row, ArrayElements.VALUE, false, false)
      table.editCellAt(row, ArrayElements.VALUE)
      table.editorComponent?.requestFocusInWindow()
    }
    .createPanel().apply { preferredSize = JBUI.size(420, 320) }

  override fun getPreferredFocusedComponent(): JComponent = table
  override fun getDimensionServiceKey(): String = "ReStudio.ArrayDialog"

  private fun stopEditing() {
    if (table.isEditing) table.cellEditor.stopCellEditing()
  }

  override fun doValidate(): ValidationInfo? =
    elements.values.indices.firstNotNullOfOrNull { row -> elements.error(row)?.let { ValidationInfo(DataBundle.message("type.error.element", row + 1, it), table) } }

  override fun doOKAction() {
    stopEditing()
    // The last element can be bad, because the validation did not see it while the user typed.
    if (doValidate() == null) super.doOKAction()
  }

  private class Renderer(private val elements: ArrayElements) : DefaultTableCellRenderer() {
    override fun getTableCellRendererComponent(table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int): Component {
      val component = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
      val error = if (column == ArrayElements.VALUE) elements.error(row) else null
      toolTipText = error
      if (!isSelected) foreground = if (error != null) JBColor.RED else if (column == 0 || value == ResultTableModel.NULL) JBColor.GRAY else table.foreground
      return component
    }
  }

  private companion object {
    const val INDEX_WIDTH = 50
  }
}

/** The elements of an array as a table: the number of the element and its value. */
internal class ArrayElements(private val element: ColumnType?, initial: List<String?>) : AbstractTableModel(), EditableModel, TypedCells {
  val values: MutableList<String?> = initial.toMutableList()

  override fun getRowCount(): Int = values.size
  override fun getColumnCount(): Int = 2
  override fun getColumnName(column: Int): String = if (column == VALUE) DataBundle.message("type.array.value") else "#"
  override fun getValueAt(row: Int, column: Int): Any = if (column == VALUE) values[row] ?: ResultTableModel.NULL else row + 1
  override fun isCellEditable(row: Int, column: Int): Boolean = column == VALUE
  override fun type(row: Int, column: Int): ColumnType? = element
  override fun isInserted(row: Int): Boolean = false

  fun error(row: Int): String? = ValueCheck.error(element, values[row])

  override fun setValueAt(value: Any?, row: Int, column: Int) {
    if (row !in values.indices) return
    values[row] = (value as? String)?.takeIf { it != ResultTableModel.NULL }
    fireTableRowsUpdated(row, row)
  }

  /** Adds a null after [row], or at the end, and gives its index. */
  fun add(row: Int): Int {
    val index = if (row in values.indices) row + 1 else values.size
    values.add(index, null)
    fireTableDataChanged()
    return index
  }

  override fun addRow() {
    add(-1)
  }

  override fun exchangeRows(oldIndex: Int, newIndex: Int) {
    values.add(newIndex, values.removeAt(oldIndex))
    fireTableDataChanged()
  }

  override fun canExchangeRows(oldIndex: Int, newIndex: Int): Boolean = true

  override fun removeRow(row: Int) {
    values.removeAt(row)
    fireTableRowsDeleted(row, row)
  }

  companion object {
    const val VALUE = 1
  }
}
