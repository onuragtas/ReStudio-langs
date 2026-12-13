package dev.restudio.data.schema

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBSplitter
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.jdbc.JdbcDialect
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import javax.swing.DefaultCellEditor
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.event.DocumentEvent
import javax.swing.table.AbstractTableModel

/**
 * The dialog of a new table ([original] is null) or of a change of the table [original]. It edits the columns, the
 * indexes and the foreign keys, and shows the DDL of the change as the user types.
 */
class TableDesignerDialog(
  project: Project,
  private val dialect: JdbcDialect,
  private val original: TableDef?,
  private val schema: String?,
) : DialogWrapper(project) {
  private val generator = DdlGenerator(dialect)
  private val nameField = JBTextField(original?.name.orEmpty(), 30)
  private val commentField = JBTextField(original?.comment.orEmpty(), 40)
  private val preview = JBTextArea().apply {
    isEditable = false
    font = JBUI.Fonts.create(java.awt.Font.MONOSPACED, font.size)
  }

  /** One column row. [original] is the column name in the database, or null for a new column. */
  class ColumnRow(
    val original: String?,
    var name: String,
    var type: String,
    var nullable: Boolean = true,
    var default: String = "",
    var primaryKey: Boolean = false,
    var autoIncrement: Boolean = false,
    var comment: String = "",
  )

  class IndexRow(var name: String, var columns: String, var unique: Boolean)

  class KeyRow(var name: String, var columns: String, var refTable: String, var refColumns: String, var onDelete: String)

  private val columns = RowModel(
    (original?.columns ?: listOf(ColumnDef("id", DdlGenerator.types(dialect).first(), nullable = false, primaryKey = true))).map {
      ColumnRow(it.name.takeIf { original != null }, it.name, it.type, it.nullable, it.default.orEmpty(), it.primaryKey, it.autoIncrement, it.comment.orEmpty())
    },
    listOf(
      Field("schema.designer.name", String::class.java, ColumnRow::name) { r, v -> r.name = v as String },
      Field("schema.designer.type", String::class.java, ColumnRow::type) { r, v -> r.type = v as String },
      Field("schema.designer.nullable", Boolean::class.javaObjectType, ColumnRow::nullable) { r, v -> r.nullable = v as Boolean },
      Field("schema.designer.default", String::class.java, ColumnRow::default) { r, v -> r.default = v as String },
      Field("schema.designer.pk", Boolean::class.javaObjectType, ColumnRow::primaryKey) { r, v -> r.primaryKey = v as Boolean },
      Field("schema.designer.identity", Boolean::class.javaObjectType, ColumnRow::autoIncrement) { r, v -> r.autoIncrement = v as Boolean },
      Field("schema.designer.comment", String::class.java, ColumnRow::comment) { r, v -> r.comment = v as String },
    ),
  ) { ColumnRow(null, "column${it + 1}", DdlGenerator.types(dialect).first()) }

  private val indexes = RowModel(
    original?.indexes.orEmpty().map { IndexRow(it.name, it.columns.joinToString(", "), it.unique) },
    listOf(
      Field("schema.designer.name", String::class.java, IndexRow::name) { r, v -> r.name = v as String },
      Field("schema.designer.columns", String::class.java, IndexRow::columns) { r, v -> r.columns = v as String },
      Field("schema.designer.unique", Boolean::class.javaObjectType, IndexRow::unique) { r, v -> r.unique = v as Boolean },
    ),
  ) { IndexRow("idx_${nameField.text.trim().ifEmpty { "table" }}_${it + 1}", "", false) }

  private val keys = RowModel(
    original?.foreignKeys.orEmpty().map {
      KeyRow(it.name.orEmpty(), it.columns.joinToString(", "), listOfNotNull(it.refSchema?.takeIf { s -> s != schema }, it.refTable).joinToString("."),
             it.refColumns.joinToString(", "), it.onDelete.orEmpty())
    },
    listOf(
      Field("schema.designer.name", String::class.java, KeyRow::name) { r, v -> r.name = v as String },
      Field("schema.designer.columns", String::class.java, KeyRow::columns) { r, v -> r.columns = v as String },
      Field("schema.designer.ref.table", String::class.java, KeyRow::refTable) { r, v -> r.refTable = v as String },
      Field("schema.designer.ref.columns", String::class.java, KeyRow::refColumns) { r, v -> r.refColumns = v as String },
      Field("schema.designer.on.delete", String::class.java, KeyRow::onDelete) { r, v -> r.onDelete = v as String },
    ),
  ) { KeyRow("fk_${nameField.text.trim().ifEmpty { "table" }}_${it + 1}", "", "", "", "") }

  init {
    title = DataBundle.message(if (original == null) "schema.designer.new.title" else "schema.designer.modify.title", original?.name ?: schema.orEmpty())
    listOf(columns, indexes, keys).forEach { it.addTableModelListener { updatePreview() } }
    listOf(nameField, commentField).forEach {
      it.document.addDocumentListener(object : DocumentAdapter() {
        override fun textChanged(e: DocumentEvent) = updatePreview()
      })
    }
    init()
    updatePreview()
  }

  override fun createCenterPanel(): JComponent {
    val top = JPanel(GridBagLayout())
    val c = GridBagConstraints().apply { anchor = GridBagConstraints.WEST; insets = JBUI.insets(2) }
    c.gridx = 0; c.gridy = 0; top.add(JBLabel(DataBundle.message("schema.designer.table")), c)
    c.gridx = 1; c.fill = GridBagConstraints.HORIZONTAL; c.weightx = 1.0; top.add(nameField, c)
    c.gridx = 0; c.gridy = 1; c.fill = GridBagConstraints.NONE; c.weightx = 0.0; top.add(JBLabel(DataBundle.message("schema.designer.table.comment")), c)
    c.gridx = 1; c.fill = GridBagConstraints.HORIZONTAL; c.weightx = 1.0; top.add(commentField, c)

    val columnTable = JBTable(columns).apply {
      columnModel.getColumn(1).cellEditor = DefaultCellEditor(ComboBox(DdlGenerator.types(dialect).toTypedArray()).apply { isEditable = true })
      listOf(2, 4, 5).forEach { columnModel.getColumn(it).maxWidth = JBUI.scale(70) }
    }
    val tabs = JBTabbedPane()
    tabs.addTab(DataBundle.message("schema.designer.columns.tab"), decorated(columnTable, columns))
    tabs.addTab(DataBundle.message("schema.designer.indexes.tab"), decorated(JBTable(indexes), indexes))
    tabs.addTab(DataBundle.message("schema.designer.keys.tab"), decorated(JBTable(keys), keys))

    val splitter = JBSplitter(true, 0.6f)
    splitter.firstComponent = tabs
    splitter.secondComponent = JPanel(BorderLayout()).apply {
      add(JBLabel(DataBundle.message("schema.designer.preview")), BorderLayout.NORTH)
      add(JBScrollPane(preview), BorderLayout.CENTER)
    }
    return JPanel(BorderLayout(0, JBUI.scale(6))).apply {
      add(top, BorderLayout.NORTH)
      add(splitter, BorderLayout.CENTER)
      preferredSize = Dimension(JBUI.scale(820), JBUI.scale(560))
    }
  }

  private fun decorated(table: JBTable, model: RowModel<*>): JComponent = ToolbarDecorator.createDecorator(table)
    .setAddAction {
      table.cellEditor?.stopCellEditing()
      model.addRow()
    }
    .setRemoveAction {
      table.cellEditor?.stopCellEditing()
      table.selectedRows.sortedDescending().forEach(model::removeRow)
    }
    .setMoveUpAction { move(table, model, -1) }
    .setMoveDownAction { move(table, model, 1) }
    .createPanel()

  private fun move(table: JBTable, model: RowModel<*>, delta: Int) {
    val row = table.selectedRow
    if (row < 0 || row + delta !in 0 until model.rowCount) return
    table.cellEditor?.stopCellEditing()
    model.swap(row, row + delta)
    table.selectionModel.setSelectionInterval(row + delta, row + delta)
  }

  /** The table as the dialog shows it now. */
  fun table(): TableDef = TableDef(
    name = nameField.text.trim(),
    schema = schema,
    columns = columns.rows.map { r ->
      ColumnDef(r.name.trim(), r.type.trim(), r.nullable && !r.primaryKey, r.default.trim().ifEmpty { null }, r.primaryKey, r.autoIncrement,
                r.comment.trim().ifEmpty { null })
    },
    foreignKeys = keys.rows.filter { it.columns.isNotBlank() && it.refTable.isNotBlank() }.map { r ->
      val ref = r.refTable.trim()
      val refSchema = if ('.' in ref) ref.substringBeforeLast('.') else schema
      ForeignKeyDef(r.name.trim().ifEmpty { null }, split(r.columns), refSchema, ref.substringAfterLast('.'), split(r.refColumns.ifBlank { r.columns }),
                    r.onDelete.trim().uppercase().ifEmpty { null })
    },
    indexes = indexes.rows.filter { it.name.isNotBlank() && it.columns.isNotBlank() }.map { IndexDef(it.name.trim(), split(it.columns), it.unique) },
    comment = commentField.text.trim().ifEmpty { null },
    primaryKeyName = original?.primaryKeyName,
  )

  /** The new column names that have another name in the database, mapped to that name. */
  private fun renames(): Map<String, String> =
    columns.rows.filter { it.original != null && it.original != it.name.trim() }.associate { it.name.trim() to it.original!! }

  /** The DDL of the dialog: CREATE TABLE for a new table, or the ALTER statements of the changes. */
  fun script(): DdlScript {
    val table = table()
    if (original == null) return generator.createTable(table)
    // A removed column has no row. A renamed column keeps its row with the old name in "original".
    return generator.alter(original, table, renames())
  }

  private fun updatePreview() {
    val text = runCatching { script().text() }.getOrElse { it.message.orEmpty() }
    preview.text = text.ifBlank { DataBundle.message("schema.designer.no.change") }
    preview.caretPosition = 0
  }

  override fun doValidate(): ValidationInfo? {
    if (nameField.text.isBlank()) return ValidationInfo(DataBundle.message("schema.designer.error.name"), nameField)
    if (columns.rows.isEmpty()) return ValidationInfo(DataBundle.message("schema.designer.error.columns"))
    columns.rows.firstOrNull { it.name.isBlank() || it.type.isBlank() }?.let { return ValidationInfo(DataBundle.message("schema.designer.error.column")) }
    val names = columns.rows.map { it.name.trim().lowercase() }
    if (names.size != names.toSet().size) return ValidationInfo(DataBundle.message("schema.designer.error.duplicate"))
    if (original != null && script().statements.isEmpty()) return ValidationInfo(DataBundle.message("schema.designer.no.change"))
    return null
  }

  override fun getPreferredFocusedComponent(): JComponent = nameField

  private fun split(text: String): List<String> = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }

  /** One column of a [RowModel]: its title key, its class, and how it reads and writes a row. */
  class Field<T>(val titleKey: String, val type: Class<*>, val get: (T) -> Any, val set: (T, Any) -> Unit)

  /** A table model of editable rows of the type [T]. [create] makes a new row from the row count. */
  class RowModel<T>(initial: List<T>, private val fields: List<Field<T>>, private val create: (Int) -> T) : AbstractTableModel() {
    val rows: MutableList<T> = initial.toMutableList()

    override fun getRowCount() = rows.size
    override fun getColumnCount() = fields.size
    override fun getColumnName(column: Int): String = DataBundle.message(fields[column].titleKey)
    override fun getColumnClass(column: Int): Class<*> = fields[column].type
    override fun isCellEditable(row: Int, column: Int) = true
    override fun getValueAt(row: Int, column: Int): Any = fields[column].get(rows[row])

    override fun setValueAt(value: Any?, row: Int, column: Int) {
      fields[column].set(rows[row], value ?: "")
      fireTableRowsUpdated(row, row)
    }

    fun addRow() {
      rows += create(rows.size)
      fireTableRowsInserted(rows.size - 1, rows.size - 1)
    }

    fun removeRow(row: Int) {
      rows.removeAt(row)
      fireTableRowsDeleted(row, row)
    }

    fun swap(a: Int, b: Int) {
      java.util.Collections.swap(rows, a, b)
      fireTableDataChanged()
    }
  }
}
