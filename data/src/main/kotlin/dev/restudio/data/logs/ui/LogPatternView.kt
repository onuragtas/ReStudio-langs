package dev.restudio.data.logs.ui

import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBLabel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.logs.LogPatterns
import dev.restudio.data.logs.LogRecord
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.SwingConstants
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/**
 * The message patterns of the loaded records, like the log patterns of Kibana: the count, the share and the pattern of
 * each group. A double click searches the records of the pattern.
 */
class LogPatternView(
  private val messageField: () -> String?,
  private val records: () -> List<LogRecord>,
  private val search: (String) -> Unit,
) : JPanel(BorderLayout()) {
  private var patterns: List<LogPatterns.Pattern> = emptyList()
  private var total = 0
  private val model = object : AbstractTableModel() {
    override fun getRowCount() = patterns.size
    override fun getColumnCount() = 3
    override fun getColumnName(column: Int) = DataBundle.message(listOf("logs.patterns.count", "logs.patterns.share", "logs.patterns.pattern")[column])
    override fun getValueAt(row: Int, column: Int): Any = when (column) {
      0 -> patterns[row].count
      1 -> "%.1f%%".format(patterns[row].count * 100.0 / total.coerceAtLeast(1))
      else -> patterns[row].text
    }
  }
  private val table = JBTable(model).apply {
    setShowGrid(false)
    emptyText.text = DataBundle.message("logs.patterns.empty")
    getAccessibleContext().accessibleName = DataBundle.message("logs.tab.patterns")
    autoResizeMode = JBTable.AUTO_RESIZE_LAST_COLUMN
    val right = DefaultTableCellRenderer().apply { horizontalAlignment = SwingConstants.RIGHT }
    columnModel.getColumn(0).apply { preferredWidth = JBUI.scale(70); maxWidth = JBUI.scale(120); cellRenderer = right }
    columnModel.getColumn(1).apply { preferredWidth = JBUI.scale(70); maxWidth = JBUI.scale(120); cellRenderer = right }
  }
  private val note = JBLabel().apply { foreground = UIUtil.getContextHelpForeground(); border = JBUI.Borders.empty(4, 8) }

  init {
    add(note, BorderLayout.NORTH)
    add(ScrollPaneFactory.createScrollPane(table, true), BorderLayout.CENTER)
    table.addMouseListener(object : MouseAdapter() {
      override fun mouseClicked(e: MouseEvent) {
        if (e.clickCount == 2 && e.button == MouseEvent.BUTTON1) selected()?.let { search(query(it, false)) }
      }

      override fun mousePressed(e: MouseEvent) = popup(e)
      override fun mouseReleased(e: MouseEvent) = popup(e)

      private fun popup(e: MouseEvent) {
        if (!e.isPopupTrigger) return
        val row = table.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
        table.selectionModel.setSelectionInterval(row, row)
        val pattern = patterns[table.convertRowIndexToModel(row)]
        JPopupMenu().apply {
          add(JMenuItem(DataBundle.message("logs.patterns.for")).apply { addActionListener { search(query(pattern, false)) } })
          add(JMenuItem(DataBundle.message("logs.patterns.out")).apply { addActionListener { search(query(pattern, true)) } })
          addSeparator()
          add(JMenuItem(DataBundle.message("logs.patterns.copy")).apply { addActionListener { CopyPasteManager.getInstance().setContents(StringSelection(pattern.text)) } })
        }.show(e.component, e.x, e.y)
      }
    })
  }

  private fun selected(): LogPatterns.Pattern? = table.selectedRow.takeIf { it >= 0 }?.let { patterns[table.convertRowIndexToModel(it)] }

  private fun query(pattern: LogPatterns.Pattern, negate: Boolean): String {
    val text = LogPatterns.query(pattern, messageField() ?: "message")
    return if (negate) "NOT ($text)" else text
  }

  /** Groups the loaded records again. */
  fun refresh() {
    val field = messageField()
    val loaded = records()
    patterns = if (field == null) emptyList() else LogPatterns.group(loaded, field)
    total = loaded.size
    note.text = if (field == null) DataBundle.message("logs.patterns.nofield") else DataBundle.message("logs.patterns.note", patterns.size, loaded.size, field)
    model.fireTableDataChanged()
  }
}
