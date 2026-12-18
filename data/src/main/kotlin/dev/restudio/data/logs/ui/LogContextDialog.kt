package dev.restudio.data.logs.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.JBColor
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.logs.LogFields
import dev.restudio.data.logs.LogFilter
import dev.restudio.data.logs.LogRecord
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.table.TableCellRenderer

/**
 * The records around [anchor], like the surrounding documents of Kibana. The check boxes keep the records of the same
 * host, pod or service. The links load more records on each side.
 */
class LogContextDialog(
  project: Project,
  private val anchor: LogRecord,
  columns: List<LogColumn>,
  look: LogLook,
  private val load: (filters: List<LogFilter>, before: Int, after: Int, done: (Pair<List<LogRecord>, List<LogRecord>>?, String?) -> Unit) -> Unit,
) : DialogWrapper(project, false) {
  private val model = LogTableModel()
  private val tables = LogTables(model, look)
  private val status = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
  private val boxes = LogFields.CONTEXT.mapNotNull { field -> anchor.text(field)?.let { value -> JBCheckBox("$field: $value", false).apply { putClientProperty(FIELD, field) } } }
    .distinctBy { it.text }.take(MAX_BOXES)
  private var before = STEP
  private var after = STEP

  init {
    title = DataBundle.message("logs.context.title")
    isModal = false
    model.setColumns(columns.map { it.copy(pinned = false) })
    tables.applyColumns(model.columns)
    val anchorBackground = JBColor(0xDDE9FF, 0x2B3D5C)
    val renderer = tables.renderer
    tables.main.setDefaultRenderer(LogRecord::class.java, object : TableCellRenderer {
      override fun getTableCellRendererComponent(table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int): Component {
        val component = renderer.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
        if (!isSelected && (value as? LogRecord)?.id == anchor.id) component.background = anchorBackground
        return component
      }
    })
    boxes.forEach { box -> box.addActionListener { reload() } }
    init()
    reload()
  }

  private fun filters() = boxes.filter { it.isSelected }.map { box -> LogFilter(box.getClientProperty(FIELD) as String, anchor.text(box.getClientProperty(FIELD) as String)) }

  private fun reload() {
    status.text = DataBundle.message("logs.loading")
    load(filters(), before, after) { result, error ->
      if (result == null) {
        status.text = error
        return@load
      }
      val (older, newer) = result
      // The newest record comes first, like the main table.
      val records = (older + newer).reversed()
      model.setRecords(records)
      val index = records.indexOfFirst { it.id == anchor.id }
      if (index >= 0) {
        tables.main.selectionModel.setSelectionInterval(index, index)
        tables.main.scrollRectToVisible(tables.main.getCellRect(index, 0, true))
      }
      status.text = DataBundle.message("logs.context.status", newer.size, older.size - (if (index >= 0) 1 else 0))
    }
  }

  override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
    preferredSize = JBUI.size(1000, 560)
    add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
      if (boxes.isNotEmpty()) add(JBLabel(DataBundle.message("logs.context.same")))
      boxes.forEach(::add)
    }, BorderLayout.NORTH)
    add(ScrollPaneFactory.createScrollPane(tables.main), BorderLayout.CENTER)
    add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(12), 0)).apply {
      add(ActionLink(DataBundle.message("logs.context.newer")) { after += STEP; reload() })
      add(ActionLink(DataBundle.message("logs.context.older")) { before += STEP; reload() })
      add(status)
    }, BorderLayout.SOUTH)
  }

  override fun createActions(): Array<Action> = arrayOf(okAction.apply { putValue(Action.NAME, DataBundle.message("logs.context.close")) })

  companion object {
    private const val STEP = 10
    private const val MAX_BOXES = 4
    private const val FIELD = "restudio.logs.field"
  }
}
