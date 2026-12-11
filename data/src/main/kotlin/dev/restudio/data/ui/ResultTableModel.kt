package dev.restudio.data.ui

import com.intellij.ui.JBColor
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.RowEdit
import java.awt.Color
import java.awt.Component
import javax.swing.JTable
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/**
 * The rows of the last result, with the changes that the user made and did not submit yet.
 *
 * A cell is editable when the result has an edit target and the column is one of its editable columns. The text
 * [NULL] in a cell is the database null.
 */
class ResultTableModel : AbstractTableModel() {
  var table: QueryResult.Table? = null
    private set
  private val changes = HashMap<Int, MutableMap<Int, String?>>()
  private val deleted = sortedSetOf<Int>()

  fun set(table: QueryResult.Table?) {
    this.table = table
    changes.clear()
    deleted.clear()
    fireTableStructureChanged()
  }

  val hasChanges: Boolean get() = changes.isNotEmpty() || deleted.isNotEmpty()

  val isEditable: Boolean get() = table?.editTarget != null

  override fun getRowCount(): Int = table?.rows?.size ?: 0
  override fun getColumnCount(): Int = table?.columns?.size ?: 0
  override fun getColumnName(column: Int): String = table?.columns?.get(column).orEmpty()

  private fun value(row: Int, column: Int): String? {
    changes[row]?.let { if (column in it) return it[column] }
    return table?.rows?.get(row)?.get(column)
  }

  override fun getValueAt(row: Int, column: Int): Any = value(row, column) ?: NULL

  override fun isCellEditable(row: Int, column: Int): Boolean {
    val target = table?.editTarget ?: return false
    return row !in deleted && getColumnName(column) in target.editableColumns
  }

  override fun setValueAt(value: Any?, row: Int, column: Int) {
    val text = (value as? String)?.takeIf { it != NULL }
    val original = table?.rows?.get(row)?.get(column)
    val rowChanges = changes.getOrPut(row) { HashMap() }
    if (text == original) rowChanges.remove(column) else rowChanges[column] = text
    if (rowChanges.isEmpty()) changes.remove(row)
    fireTableCellUpdated(row, column)
  }

  fun isChanged(row: Int, column: Int): Boolean = changes[row]?.containsKey(column) == true

  fun isDeleted(row: Int): Boolean = row in deleted

  /** Marks [rows] for delete, or removes the mark when all of them have it. */
  fun toggleDelete(rows: IntArray) {
    if (table?.editTarget == null || rows.isEmpty()) return
    if (rows.all { it in deleted }) deleted.removeAll(rows.toSet()) else deleted.addAll(rows.toList())
    fireTableDataChanged()
  }

  fun revert() {
    changes.clear()
    deleted.clear()
    fireTableDataChanged()
  }

  /** The changes as row edits. A deleted row gives only its delete. */
  fun edits(): List<RowEdit> {
    val table = table ?: return emptyList()
    val target = table.editTarget ?: return emptyList()
    fun key(row: Int) = target.keyColumns.associateWith { table.rows[row][table.columns.indexOf(it)] }
    val result = mutableListOf<RowEdit>()
    for ((row, columns) in changes.toSortedMap()) {
      if (row in deleted) continue
      result += RowEdit.Update(key(row), columns.mapKeys { table.columns[it.key] })
    }
    for (row in deleted) result += RowEdit.Delete(key(row))
    return result
  }

  companion object {
    const val NULL = "<null>"
  }
}

/** Shows a changed cell with a colored background, a deleted row in gray and a null in gray. */
class ResultCellRenderer(private val model: ResultTableModel) : DefaultTableCellRenderer() {
  override fun getTableCellRendererComponent(table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int): Component {
    val component = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
    val modelRow = table.convertRowIndexToModel(row)
    val modelColumn = table.convertColumnIndexToModel(column)
    if (!isSelected) {
      background = when {
        model.isDeleted(modelRow) -> DELETED
        model.isChanged(modelRow, modelColumn) -> CHANGED
        else -> table.background
      }
      foreground = if (model.isDeleted(modelRow) || value == ResultTableModel.NULL) JBColor.GRAY else table.foreground
    }
    return component
  }

  companion object {
    private val CHANGED = JBColor(Color(0xD8E9FF), Color(0x2D4058))
    private val DELETED = JBColor(Color(0xF5DADA), Color(0x4A2E2E))
  }
}
