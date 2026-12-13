package dev.restudio.data.grid

import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.CheckBoxList
import com.intellij.ui.ColorPanel
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.ui.ResultTableModel
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.DefaultListCellRenderer
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.RowFilter
import javax.swing.event.DocumentEvent
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableRowSorter

/** Shows SQL text with a Copy button: the preview of the pending changes and the generated statements. */
class SqlTextDialog(project: Project, title: String, private val text: String) : DialogWrapper(project) {
  init {
    this.title = title
    setOKButtonText(DataBundle.message("grid.sql.close"))
    init()
  }

  override fun createCenterPanel(): JComponent {
    val area = JBTextArea(text).apply {
      isEditable = false
      font = Font(Font.MONOSPACED, Font.PLAIN, font.size)
    }
    return JBScrollPane(area).apply { preferredSize = JBUI.size(700, 400) }
  }

  override fun createActions(): Array<Action> = arrayOf(object : AbstractAction(DataBundle.message("grid.sql.copy")) {
    override fun actionPerformed(e: ActionEvent?) {
      CopyPasteManager.getInstance().setContents(StringSelection(text))
      close(OK_EXIT_CODE)
    }
  }, okAction)
}

/**
 * Lets the user pick some of [values], for the filter by values of a column. All values are checked at first. A null
 * value shows as the null marker.
 */
class ValuesDialog(project: Project, column: String, private val values: List<String?>) : DialogWrapper(project) {
  private val list = CheckBoxList<Int>()
  private val search = SearchTextField(false)
  private val checked = values.indices.toMutableSet()

  init {
    title = DataBundle.message("grid.filter.values.title", column)
    fill("")
    search.addDocumentListener(object : DocumentAdapter() {
      override fun textChanged(e: DocumentEvent) = fill(search.text)
    })
    init()
  }

  private fun fill(text: String) {
    list.clear()
    values.forEachIndexed { i, value ->
      val label = value ?: ResultTableModel.NULL
      if (text.isEmpty() || label.contains(text, ignoreCase = true)) list.addItem(i, label, i in checked)
    }
    list.setCheckBoxListListener { index, value ->
      list.getItemAt(index)?.let { if (value) checked += it else checked -= it }
    }
  }

  override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
    add(search, BorderLayout.NORTH)
    add(JBScrollPane(list).apply { preferredSize = JBUI.size(320, 360) }, BorderLayout.CENTER)
  }

  override fun getPreferredFocusedComponent(): JComponent = search

  /** The checked values. */
  val selected: List<String?> get() = checked.sorted().map { values[it] }
}

/** Shows or hides the columns of a grid. The header of the table orders the columns by drag and drop. */
class ColumnsDialog(project: Project, private val columns: List<String>, hidden: Set<String>) : DialogWrapper(project) {
  private val list = CheckBoxList<String>()
  private val search = SearchTextField(false)
  private val visible = columns.filterNot { it in hidden }.toMutableSet()

  init {
    title = DataBundle.message("grid.columns.title")
    fill("")
    list.setCheckBoxListListener { index, value -> list.getItemAt(index)?.let { if (value) visible += it else visible -= it } }
    search.addDocumentListener(object : DocumentAdapter() {
      override fun textChanged(e: DocumentEvent) = fill(search.text)
    })
    init()
  }

  private fun fill(text: String) {
    list.clear()
    columns.filter { text.isEmpty() || it.contains(text, ignoreCase = true) }.forEach { list.addItem(it, it, it in visible) }
  }

  override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
    add(search, BorderLayout.NORTH)
    add(JBScrollPane(list).apply { preferredSize = JBUI.size(320, 360) }, BorderLayout.CENTER)
  }

  override fun getPreferredFocusedComponent(): JComponent = search

  val hiddenColumns: Set<String> get() = columns.filterNot { it in visible }.toSet()
}

/** Makes one color rule of the rows. */
class ColorRuleDialog(project: Project, columns: List<String>, column: String?, value: String?) : DialogWrapper(project) {
  private val anyColumn = DataBundle.message("grid.color.any.column")
  private val columnBox = ComboBox((listOf(anyColumn) + columns).toTypedArray()).apply { selectedItem = column ?: anyColumn }
  private val comparisonBox = ComboBox(Comparison.entries.toTypedArray()).apply {
    renderer = object : DefaultListCellRenderer() {
      override fun getListCellRendererComponent(list: javax.swing.JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean) =
        super.getListCellRendererComponent(list, (value as? Comparison)?.let { DataBundle.message(it.key) }, index, isSelected, cellHasFocus)
    }
  }
  private val valueField = JBTextField(value.orEmpty(), 20)
  private val colorPanel = ColorPanel().apply { selectedColor = Color(0xFFE8A0) }

  init {
    title = DataBundle.message("grid.color.title")
    init()
  }

  override fun createCenterPanel(): JComponent = panel {
    row(DataBundle.message("grid.color.column")) { cell(columnBox).align(AlignX.FILL) }
    row(DataBundle.message("grid.color.comparison")) { cell(comparisonBox).align(AlignX.FILL) }
    row(DataBundle.message("grid.color.value")) { cell(valueField).align(AlignX.FILL) }
    row(DataBundle.message("grid.color.color")) { cell(colorPanel) }
  }

  val rule: ColorRule
    get() = ColorRule(
      (columnBox.selectedItem as String).takeIf { it != anyColumn }.orEmpty(),
      comparisonBox.selectedItem as Comparison,
      valueField.text,
      (colorPanel.selectedColor ?: Color.YELLOW).rgb and 0xFFFFFF,
    )
}

/**
 * Shows one row as a list of fields: the record view. The arrows go to the previous and the next row. A change of a
 * value changes the cell of the grid, so it goes to the database on Submit.
 */
class RecordDialog(project: Project, private val model: ResultTableModel, private val rows: List<Int>, start: Int) : DialogWrapper(project) {
  private var position = start.coerceIn(0, (rows.size - 1).coerceAtLeast(0))
  private val fields = object : AbstractTableModel() {
    override fun getRowCount() = model.columnCount
    override fun getColumnCount() = 2
    override fun getColumnName(column: Int) = DataBundle.message(if (column == 0) "grid.record.column" else "grid.record.value")
    override fun getValueAt(row: Int, column: Int): Any = if (column == 0) model.getColumnName(row) else model.getValueAt(rows[position], row)
    override fun isCellEditable(row: Int, column: Int) = column == 1 && model.isCellEditable(rows[position], row)
    override fun setValueAt(value: Any?, row: Int, column: Int) {
      model.setValueAt(value, rows[position], row)
      fireTableCellUpdated(row, column)
    }
  }
  private val table = JBTable(fields)
  private val previous = object : AbstractAction(DataBundle.message("grid.record.previous")) {
    override fun actionPerformed(e: ActionEvent?) = go(-1)
  }
  private val next = object : AbstractAction(DataBundle.message("grid.record.next")) {
    override fun actionPerformed(e: ActionEvent?) = go(+1)
  }

  init {
    table.setDefaultEditor(Any::class.java, dev.restudio.data.ui.ResultCellEditor())
    isModal = false
    update()
    init()
  }

  private fun go(step: Int) {
    if (table.isEditing) table.cellEditor.stopCellEditing()
    position = (position + step).coerceIn(0, rows.size - 1)
    update()
  }

  private fun update() {
    title = DataBundle.message("grid.record.title", position + 1, rows.size)
    previous.isEnabled = position > 0
    next.isEnabled = position < rows.size - 1
    fields.fireTableDataChanged()
  }

  override fun createCenterPanel(): JComponent = JBScrollPane(table).apply { preferredSize = JBUI.size(520, 420) }

  override fun createLeftSideActions(): Array<Action> = arrayOf(previous, next)

  override fun createActions(): Array<Action> = arrayOf(okAction)

  /** The shown row, for the tests. */
  val shownRow: Int get() = rows[position]
}

/**
 * Lets the user pick a row of the referenced table, for the value of a foreign key cell. A double click or OK picks
 * the selected row.
 */
class ReferencePickerDialog(project: Project, title: String, private val columns: List<String>, private val rows: List<List<String?>>) :
  DialogWrapper(project) {
  private val model = object : AbstractTableModel() {
    override fun getRowCount() = rows.size
    override fun getColumnCount() = columns.size
    override fun getColumnName(column: Int) = columns[column]
    override fun getValueAt(row: Int, column: Int): Any = rows[row][column] ?: ResultTableModel.NULL
  }
  private val table = JBTable(model).apply {
    setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
    autoResizeMode = JBTable.AUTO_RESIZE_OFF
  }
  private val sorter = TableRowSorter(model)
  private val search = SearchTextField(false)

  init {
    this.title = title
    table.rowSorter = sorter
    if (rows.isNotEmpty()) table.setRowSelectionInterval(0, 0)
    search.addDocumentListener(object : DocumentAdapter() {
      override fun textChanged(e: DocumentEvent) {
        val text = search.text.trim()
        sorter.rowFilter = if (text.isEmpty()) null else object : RowFilter<AbstractTableModel, Int>() {
          override fun include(entry: Entry<out AbstractTableModel, out Int>) =
            (0 until entry.valueCount).any { entry.getStringValue(it).contains(text, ignoreCase = true) }
        }
        if (table.rowCount > 0) table.setRowSelectionInterval(0, 0)
      }
    })
    table.addMouseListener(object : MouseAdapter() {
      override fun mouseClicked(e: MouseEvent) {
        if (e.clickCount == 2 && table.selectedRow >= 0) doOKAction()
      }
    })
    init()
  }

  override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
    add(search, BorderLayout.NORTH)
    add(JBScrollPane(table).apply { preferredSize = Dimension(JBUI.scale(640), JBUI.scale(360)) }, BorderLayout.CENTER)
  }

  override fun getPreferredFocusedComponent(): JComponent = search

  /** The picked row, or null. */
  val pickedRow: List<String?>? get() = table.selectedRow.takeIf { it >= 0 }?.let { rows[table.convertRowIndexToModel(it)] }
}
