package dev.restudio.data.ui

import com.intellij.ui.JBColor
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.RowEdit
import dev.restudio.data.types.ColumnType
import dev.restudio.data.types.ValueCheck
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
class ResultTableModel : AbstractTableModel(), TypedCells {
  var table: QueryResult.Table? = null
    private set
  private val changes = HashMap<Int, MutableMap<Int, String?>>()
  private val deleted = sortedSetOf<Int>()

  /** The new rows. They come after the rows of [table]. A missing column gets its default in the database. */
  private val inserted = ArrayList<MutableMap<Int, String?>>()

  /** True after a submit found errors. Only then a new row shows its missing values in red, because it starts without values. */
  var showMissing: Boolean = false
    set(value) {
      field = value
      if (rowCount > 0) fireTableRowsUpdated(0, rowCount - 1)
    }

  /** The model columns whose values are all numbers. The cells of these columns align to the right, like DataGrip. */
  private var numericColumns: Set<Int> = emptySet()

  fun isNumeric(column: Int): Boolean = column in numericColumns

  fun set(table: QueryResult.Table?) {
    showMissing = false
    this.table = table
    numericColumns = table?.let(::numericColumns).orEmpty()
    changes.clear()
    deleted.clear()
    inserted.clear()
    fireTableStructureChanged()
  }

  /** The columns of [table] whose first [NUMBER_SAMPLE] values that are not null are all numbers. */
  private fun numericColumns(table: QueryResult.Table): Set<Int> = table.columns.indices.filter { column ->
    val values = table.rows.asSequence().take(NUMBER_SAMPLE).mapNotNull { it.getOrNull(column) }.toList()
    values.isNotEmpty() && values.all(NUMBER::matches)
  }.toSet()

  val hasChanges: Boolean get() = changes.isNotEmpty() || deleted.isNotEmpty() || inserted.isNotEmpty()

  val canInsert: Boolean get() = table?.editTarget?.canInsert == true

  private val baseRows: Int get() = table?.rows?.size ?: 0

  override fun isInserted(row: Int): Boolean = row >= baseRows

  /** Adds an empty new row and gives its index. */
  fun addRow(): Int = addRow(emptyMap())

  /** Adds a new row with [values] by the column index and gives its index. A missing column gets its default. */
  fun addRow(values: Map<Int, String?>): Int {
    check(canInsert)
    inserted += HashMap(values)
    val row = baseRows + inserted.size - 1
    fireTableRowsInserted(row, row)
    return row
  }

  /** The unsaved changes, for undo and redo. Two snapshots of the same changes are equal. */
  data class Snapshot(val cells: Map<Int, Map<Int, String?>>, val deleted: Set<Int>, val inserted: List<Map<Int, String?>>)

  fun snapshot(): Snapshot = Snapshot(changes.mapValues { HashMap(it.value) }, deleted.toSet(), inserted.map { HashMap(it) })

  fun restore(snapshot: Snapshot) {
    changes.clear()
    snapshot.cells.forEach { (row, cells) -> changes[row] = HashMap(cells) }
    deleted.clear()
    deleted.addAll(snapshot.deleted)
    inserted.clear()
    snapshot.inserted.forEach { inserted += HashMap(it) }
    fireTableDataChanged()
  }

  /** The value of a cell, with null for the database null and for a default of a new row. */
  fun valueOrNull(row: Int, column: Int): String? = value(row, column)

  val isEditable: Boolean get() = table?.editTarget != null

  override fun getRowCount(): Int = baseRows + inserted.size
  override fun getColumnCount(): Int = table?.columns?.size ?: 0
  override fun getColumnName(column: Int): String = table?.columns?.get(column).orEmpty()

  private fun value(row: Int, column: Int): String? {
    if (isInserted(row)) return inserted[row - baseRows].let { if (column in it) it[column] else DEFAULT }
    changes[row]?.let { if (column in it) return it[column] }
    return table?.rows?.get(row)?.get(column)
  }

  override fun getValueAt(row: Int, column: Int): Any = value(row, column) ?: NULL

  override fun isCellEditable(row: Int, column: Int): Boolean {
    val target = table?.editTarget ?: return false
    if (isInserted(row)) return true
    return row !in deleted && getColumnName(column) in target.editableColumns
  }

  override fun setValueAt(value: Any?, row: Int, column: Int) {
    val text = (value as? String)?.takeIf { it != NULL }
    if (isInserted(row)) {
      if (value == DEFAULT) inserted[row - baseRows].remove(column) else inserted[row - baseRows][column] = text
      fireTableCellUpdated(row, column)
      return
    }
    val original = table?.rows?.get(row)?.get(column)
    val rowChanges = changes.getOrPut(row) { HashMap() }
    if (text == original) rowChanges.remove(column) else rowChanges[column] = text
    if (rowChanges.isEmpty()) changes.remove(row)
    fireTableCellUpdated(row, column)
  }

  fun isChanged(row: Int, column: Int): Boolean =
    if (isInserted(row)) inserted[row - baseRows].containsKey(column) else changes[row]?.containsKey(column) == true

  fun isDeleted(row: Int): Boolean = row in deleted

  /** Marks [rows] for delete, or removes the mark when all of them have it. */
  fun toggleDelete(selected: IntArray) {
    if (table?.editTarget == null || selected.isEmpty()) return
    // A new row has nothing to delete in the database: it goes away at once.
    selected.filter(::isInserted).sortedDescending().forEach { inserted.removeAt(it - baseRows) }
    val rows = selected.filterNot(::isInserted)
    if (rows.isNotEmpty()) {
      if (rows.all { it in deleted }) deleted.removeAll(rows.toSet()) else deleted.addAll(rows)
    }
    fireTableDataChanged()
  }

  fun revert() {
    changes.clear()
    deleted.clear()
    inserted.clear()
    showMissing = false
    fireTableDataChanged()
  }

  /** The type of a cell, or null when the source does not give one. */
  override fun type(row: Int, column: Int): ColumnType? {
    val target = table?.editTarget ?: return null
    if (target.rowTypes.isEmpty() || isInserted(row)) return target.types[getColumnName(column)]
    return target.rowTypes.getOrNull(row)?.getOrNull(column)
  }

  /** The message for a changed cell that does not fit its column, or null. The other cells come from the database, so they are good. */
  fun error(row: Int, column: Int): String? = error(row, column, showMissing)

  private fun error(row: Int, column: Int, missing: Boolean): String? = when {
    isDeleted(row) -> null
    isChanged(row, column) -> ValueCheck.error(type(row, column), value(row, column))
    isInserted(row) && missing -> ValueCheck.missing(type(row, column))
    else -> null
  }

  data class CellError(val row: Int, val column: Int, val message: String)

  /** All the changed cells that do not fit their columns. */
  fun errors(): List<CellError> {
    val rows = changes.keys.sorted() + (baseRows until rowCount)
    return rows.flatMap { row -> (0 until columnCount).mapNotNull { column -> error(row, column, missing = true)?.let { CellError(row, column, it) } } }
  }

  /** The changes as row edits. A deleted row gives only its delete. */
  fun edits(): List<RowEdit> {
    val table = table ?: return emptyList()
    val target = table.editTarget ?: return emptyList()
    fun key(row: Int) = target.keyColumns.associateWith { table.rows[row][table.columns.indexOf(it)] }
    fun types(row: Int, changes: Set<Int>): Map<String, ColumnType> {
      if (target.rowTypes.isEmpty()) return emptyMap()
      val columns = changes + target.keyColumns.map { table.columns.indexOf(it) }
      return columns.mapNotNull { column -> type(row, column)?.let { table.columns[column] to it } }.toMap()
    }
    val result = mutableListOf<RowEdit>()
    for ((row, columns) in changes.toSortedMap()) {
      if (row in deleted) continue
      result += RowEdit.Update(key(row), columns.mapKeys { table.columns[it.key] }, types(row, columns.keys))
    }
    for (row in deleted) result += RowEdit.Delete(key(row), types(row, emptySet()))
    for (values in inserted) result += RowEdit.Insert(values.mapKeys { table.columns[it.key] })
    return result
  }

  companion object {
    const val NULL = "<null>"

    /** The text of a column that a new row does not set. */
    const val DEFAULT = "<default>"

    /** The rows that decide if a column holds numbers. */
    private const val NUMBER_SAMPLE = 100

    /** A number as a database gives it. A text with a leading zero, such as a postal code, is not a number. */
    private val NUMBER = Regex("""-?(0|[1-9]\d*)(\.\d+)?([eE][-+]?\d+)?""")
  }
}

/** Shows a changed cell with a colored background, a deleted row in gray and a null in gray. */
class ResultCellRenderer(private val model: ResultTableModel) : DefaultTableCellRenderer() {
  /** The background of a row by its model index, from the color rules of the grid, or null. */
  var rowColor: ((Int) -> Color?)? = null

  /** The shown text of a cell value by the model row and column, for the display forms and the relation hints. */
  var display: ((Int, Int, String) -> String)? = null

  override fun getTableCellRendererComponent(table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int): Component {
    val modelRow = table.convertRowIndexToModel(row)
    val modelColumn = table.convertColumnIndexToModel(column)
    val text = value as? String
    val shown = if (text != null && text != ResultTableModel.NULL && text != ResultTableModel.DEFAULT) display?.invoke(modelRow, modelColumn, text) ?: text else value
    val component = super.getTableCellRendererComponent(table, shown, isSelected, hasFocus, row, column)
    horizontalAlignment = if (model.isNumeric(modelColumn)) RIGHT else LEFT
    // A long value shows whole in the tooltip, because the column cuts it.
    val error = model.error(modelRow, modelColumn)
    toolTipText = error ?: (value as? String)?.takeIf { it.length > TOOLTIP_LENGTH }?.take(TOOLTIP_MAX)
    // A selected cell keeps the color of its error, so the user sees it after a failed submit.
    if (isSelected && error != null) {
      background = ERROR
      foreground = table.foreground
    }
    else if (!isSelected) {
      background = when {
        error != null -> ERROR
        model.isDeleted(modelRow) -> DELETED
        model.isInserted(modelRow) -> INSERTED
        model.isChanged(modelRow, modelColumn) -> CHANGED
        else -> rowColor?.invoke(modelRow) ?: table.background
      }
      foreground = if (model.isDeleted(modelRow) || value == ResultTableModel.NULL || value == ResultTableModel.DEFAULT) JBColor.GRAY else table.foreground
    }
    return component
  }

  companion object {
    private val CHANGED = JBColor(Color(0xD8E9FF), Color(0x2D4058))
    private val DELETED = JBColor(Color(0xF5DADA), Color(0x4A2E2E))
    private val ERROR = JBColor(Color(0xF7A6A6), Color(0x8C2F2F))
    private const val TOOLTIP_LENGTH = 30
    private const val TOOLTIP_MAX = 2000
    private val INSERTED = JBColor(Color(0xDDF4DD), Color(0x2E4A33))
  }
}

/**
 * Edits a cell as text. A cell that shows [ResultTableModel.NULL] or [ResultTableModel.DEFAULT] starts empty, so the
 * typed text does not join the marker. An empty text in such a cell keeps the marker.
 */
class ResultCellEditor : javax.swing.DefaultCellEditor(com.intellij.ui.components.JBTextField()) {
  private var marker: String? = null

  init {
    clickCountToStart = 2
  }

  override fun getTableCellEditorComponent(table: JTable, value: Any?, isSelected: Boolean, row: Int, column: Int): Component {
    marker = (value as? String)?.takeIf { it == ResultTableModel.NULL || it == ResultTableModel.DEFAULT }
    return super.getTableCellEditorComponent(table, if (marker != null) "" else value, isSelected, row, column)
  }

  override fun getCellEditorValue(): Any? {
    val text = super.getCellEditorValue() as? String
    return if (text.isNullOrEmpty() && marker != null) marker else text
  }
}
