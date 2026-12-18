package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.api.QueryResult
import dev.restudio.data.graylog.GraylogSession
import dev.restudio.data.graylog.GraylogWidget
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.BoxLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The widgets of a Graylog dashboard as tables, one below the other, in the order of the tabs and the positions. The
 * time range is the range of each widget, or one range for all widgets.
 */
class GraylogDashboardEditor(project: Project, file: SourceFile) : SourceEditor(project, file) {
  private val dashboard = file.node!!.path.getValue(GraylogSession.DASHBOARD)
  private val status = JBLabel().apply { border = JBUI.Borders.empty(4, 8) }
  private val range = ComboBox(DefaultComboBoxModel(RANGES.toTypedArray())).apply {
    renderer = textRenderer { seconds -> if (seconds == 0L) DataBundle.message("graylog.dashboard.range.widgets") else DataBundle.message("graylog.dashboard.range.last", label(seconds)) }
    addActionListener { load() }
  }
  private val widgets = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
  private val views = mutableListOf<ResultView>()

  init {
    val bar = toolbar("ReStudioGraylogDashboard", listOf(
      action("data.editor.refresh", AllIcons.Actions.Refresh) { load() }.withShortcut(DataShortcut.REFRESH, content),
    ), widgets)
    content.add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
      add(bar)
      add(JBLabel(DataBundle.message("graylog.dashboard.range")).apply { border = JBUI.Borders.emptyLeft(8) })
      add(range)
      add(status)
    }, BorderLayout.NORTH)
    content.add(JBScrollPane(widgets).apply { verticalScrollBar.unitIncrement = JBUI.scale(16) }, BorderLayout.CENTER)
    load()
  }

  private fun load() {
    status.text = DataBundle.message("graylog.dashboard.loading")
    val seconds = (range.item ?: 0L).takeIf { it > 0 }
    background({ session ->
      (session as? GraylogSession ?: error("Not a Graylog connection")).dashboards.run(dashboard, seconds)
    }, failed = { e -> status.text = e.message ?: e.javaClass.simpleName }) { show(it) }
  }

  private fun show(result: List<GraylogWidget>) {
    widgets.removeAll()
    views.clear()
    var tab: String? = null
    for (widget in result) {
      if (widget.tab != tab && result.any { it.tab != widget.tab }) {
        tab = widget.tab
        widgets.add(header(widget.tab.ifEmpty { DataBundle.message("graylog.dashboard.page") }, bold = true))
      }
      val total = widget.total?.let { " — " + DataBundle.message("graylog.dashboard.total", it) }.orEmpty()
      widgets.add(header(widget.title + total, bold = false))
      when {
        widget.error != null -> widgets.add(note(widget.error))
        widget.columns.isEmpty() -> widgets.add(note(DataBundle.message("graylog.dashboard.no.table", widget.type)))
        else -> {
          val view = ResultView()
          view.set(QueryResult.Table(widget.columns, widget.rows, false, 0))
          views += view
          val rows = widget.rows.size.coerceIn(1, MAX_VISIBLE_ROWS)
          widgets.add(JBScrollPane(view.table).apply {
            alignmentX = JComponent.LEFT_ALIGNMENT
            val height = view.table.rowHeight * (rows + 1) + JBUI.scale(8)
            preferredSize = Dimension(preferredSize.width, height)
            maximumSize = Dimension(Int.MAX_VALUE, height)
          })
        }
      }
    }
    status.text = DataBundle.message("graylog.dashboard.widgets", result.size)
    widgets.revalidate()
    widgets.repaint()
  }

  private fun header(text: String, bold: Boolean) = JBLabel(text).apply {
    alignmentX = JComponent.LEFT_ALIGNMENT
    border = JBUI.Borders.empty(if (bold) 12 else 8, 8, 4, 8)
    if (bold) font = font.deriveFont(java.awt.Font.BOLD, font.size2D + 1)
  }

  private fun note(text: String) = JBLabel(text).apply {
    alignmentX = JComponent.LEFT_ALIGNMENT
    foreground = UIUtil.getContextHelpForeground()
    border = JBUI.Borders.empty(0, 16, 4, 8)
  }

  override val loadedRows: Int get() = views.sumOf { it.model.rowCount }

  override fun getPreferredFocusedComponent(): JComponent = widgets

  companion object {
    private const val MAX_VISIBLE_ROWS = 12
    private val RANGES = listOf(0L, 300L, 900L, 3600L, 4 * 3600L, 24 * 3600L, 7 * 24 * 3600L)

    private fun label(seconds: Long) = when {
      seconds % 86400 == 0L -> "${seconds / 86400}d"
      seconds % 3600 == 0L -> "${seconds / 3600}h"
      else -> "${seconds / 60}m"
    }
  }
}
