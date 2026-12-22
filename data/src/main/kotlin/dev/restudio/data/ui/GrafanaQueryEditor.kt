package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.ai.mcp.McpGrafanaTools
import dev.restudio.data.grafana.GrafanaApi
import dev.restudio.data.grafana.GrafanaDatasource
import dev.restudio.data.grafana.GrafanaSession
import dev.restudio.data.grafana.MetricResult
import dev.restudio.data.grafana.ui.MetricChart
import dev.restudio.data.logs.TimeRange
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.time.Duration
import java.time.Instant
import javax.swing.DefaultComboBoxModel
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/**
 * The metric view of a Grafana data source: a PromQL or MetricsQL query over a time range, a line chart of the series,
 * and a table with the statistics and the gaps of each series. Ctrl+Enter (Cmd+Enter on macOS) runs the query. The
 * view keeps the last query of each data source.
 */
class GrafanaQueryEditor(project: Project, file: SourceFile) : SourceEditor(project, file) {
  private var uid = file.node!!.path.getValue(GrafanaSession.DATASOURCE)
  private val memory get() = "restudio.grafana.query.${file.connectionId}.$uid"
  /** The data sources that the view can query: the metrics sources and Loki, for its metric queries. */
  private val datasource = ComboBox<dev.restudio.data.grafana.GrafanaDatasource>().apply {
    renderer = textRenderer { source: dev.restudio.data.grafana.GrafanaDatasource -> "${source.name} (${source.type})" }
    getAccessibleContext().accessibleName = DataBundle.message("grafana.datasource.name")
  }
  private val instant = com.intellij.ui.components.JBCheckBox(DataBundle.message("grafana.query.instant")).apply {
    toolTipText = DataBundle.message("grafana.query.instant.tooltip")
    addActionListener { run() }
  }
  /** A panel of a dashboard opens the view with its query. */
  private val initial = file.node!!.path[GrafanaSession.QUERY]
  private val query = JBTextArea(initial ?: PropertiesComponent.getInstance(project).getValue(memory, "up"), 3, 60).apply {
    lineWrap = true
    font = com.intellij.openapi.editor.colors.EditorColorsManager.getInstance().globalScheme.getFont(com.intellij.openapi.editor.colors.EditorFontType.PLAIN)
    getAccessibleContext().accessibleName = DataBundle.message("grafana.query.name")
    addKeyListener(object : KeyAdapter() {
      override fun keyPressed(e: KeyEvent) {
        if (e.keyCode == KeyEvent.VK_ENTER && (e.isControlDown || e.isMetaDown)) {
          e.consume()
          run()
        }
      }
    })
  }
  private val range = ComboBox(DefaultComboBoxModel(TimeRange.PRESETS.map { it.seconds }.toTypedArray())).apply {
    selectedItem = 3600L
    renderer = textRenderer { seconds: Long -> DataBundle.message("grafana.range.last", TimeRange.shortName(seconds)) }
    getAccessibleContext().accessibleName = DataBundle.message("grafana.range.name")
    addActionListener { run() }
  }
  private val step = JBTextField(6).apply {
    emptyText.text = DataBundle.message("grafana.step.auto")
    getAccessibleContext().accessibleName = DataBundle.message("grafana.step.name")
  }
  private val status = JBLabel().apply {
    border = JBUI.Borders.empty(4, 8)
    foreground = UIUtil.getContextHelpForeground()
  }
  val chart = MetricChart()
  private val model = SeriesModel()
  val table = JBTable(model).apply {
    selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
    setDefaultRenderer(Any::class.java, SeriesRenderer())
    emptyText.text = DataBundle.message("grafana.series.empty")
    getAccessibleContext().accessibleName = DataBundle.message("grafana.series.name")
    selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) chart.highlighted = selectedRow.takeIf { row -> row >= 0 }?.let(::convertRowIndexToModel) ?: -1 }
  }
  private var source: GrafanaDatasource? = null

  init {
    val bar = toolbar("ReStudioGrafanaQuery", listOf(
      action("grafana.action.run", AllIcons.Actions.Execute) { run() },
      action("grafana.action.metrics", AllIcons.Nodes.DataTables) { pickMetric() },
    ), query)
    val options = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
      add(bar)
      add(datasource)
      add(range)
      add(instant)
      add(JBLabel(DataBundle.message("grafana.step")))
      add(step)
      add(status)
    }
    content.add(JPanel(BorderLayout(0, JBUI.scale(4))).apply {
      border = JBUI.Borders.empty(6, 8, 4, 8)
      add(JBScrollPane(query), BorderLayout.CENTER)
      add(options, BorderLayout.SOUTH)
    }, BorderLayout.NORTH)
    content.add(JBSplitter(true, 0.65f).apply {
      firstComponent = chart
      secondComponent = JBScrollPane(table)
    }, BorderLayout.CENTER)
    loadSources()
  }

  /** Fills the data source list, then runs the query. A change of the data source runs it again. */
  private fun loadSources() {
    background({ session ->
      (session as? GrafanaSession ?: error("Not a Grafana connection")).api.datasources().filter { it.family != dev.restudio.data.grafana.GrafanaDatasource.Family.OTHER }
    }, failed = { e -> status.text = (e.message ?: e.javaClass.simpleName).lineSequence().first() }) { sources ->
      datasource.model = javax.swing.DefaultComboBoxModel(sources.toTypedArray())
      sources.firstOrNull { it.uid == uid }?.let { datasource.selectedItem = it }
      datasource.addActionListener {
        val chosen = datasource.selectedItem as? dev.restudio.data.grafana.GrafanaDatasource ?: return@addActionListener
        if (chosen.uid == uid) return@addActionListener
        uid = chosen.uid
        run()
      }
      run()
    }
  }

  /** Runs the query over the selected range. */
  fun run() {
    val text = query.text.trim()
    if (text.isEmpty()) return
    PropertiesComponent.getInstance(project).setValue(memory, text)
    val seconds = range.item ?: 3600L
    val to = Instant.now()
    val from = to.minusSeconds(seconds)
    val stepText = step.text.trim()
    val chosen = if (stepText.isEmpty()) GrafanaApi.autoStep(from, to) else McpGrafanaTools.duration(stepText) ?: run {
      status.text = DataBundle.message("grafana.step.invalid")
      return
    }
    status.text = DataBundle.message("grafana.running")
    val started = System.nanoTime()
    val sourceUid = uid
    val once = instant.isSelected
    background({ session ->
      val grafana = session as? GrafanaSession ?: error("Not a Grafana connection")
      val datasource = grafana.api.datasource(sourceUid)
      datasource to grafana.api.query(datasource, text, from, to, chosen, once)
    }, failed = { e -> status.text = (e.message ?: e.javaClass.simpleName).lineSequence().first().take(300) }) { (datasource, result) ->
      source = datasource
      show(result, from, to, chosen, (System.nanoTime() - started) / 1_000_000)
    }
  }

  private fun show(result: MetricResult, from: Instant, to: Instant, step: Duration, millis: Long) {
    chart.show(result.series, from, to, step)
    model.set(result, from, to, step)
    // The color column is narrow, the series column wide; the numbers share the rest.
    table.columnModel.getColumn(0).apply { preferredWidth = JBUI.scale(24); maxWidth = JBUI.scale(30) }
    table.columnModel.getColumn(1).preferredWidth = JBUI.scale(420)
    val warnings = result.warnings.firstOrNull()?.let { "  ·  $it" }.orEmpty()
    status.text = DataBundle.message("grafana.status", result.series.size, millis, "${step.seconds}s") + warnings
  }

  /** A list of the metric names of the data source. The chosen name goes into the query. */
  private fun pickMetric() {
    background({ session ->
      val grafana = session as? GrafanaSession ?: error("Not a Grafana connection")
      grafana.api.metricNames(grafana.api.datasource(uid), null)
    }) { names ->
      JBPopupFactory.getInstance().createPopupChooserBuilder(names)
        .setTitle(DataBundle.message("grafana.metrics.title"))
        .setNamerForFiltering { it }
        .setItemChosenCallback { name ->
          query.text = name
          run()
        }
        .createPopup()
        .showUnderneathOf(query)
    }
  }

  override val loadedRows: Int get() = model.rowCount

  override fun getPreferredFocusedComponent(): javax.swing.JComponent = query

  /** The rows of the series table: the color, the series, the statistics and the gaps. */
  private class SeriesModel : AbstractTableModel() {
    private var rows: List<List<Any?>> = emptyList()
    private val columns = listOf("", "grafana.column.series", "grafana.column.last", "grafana.column.min", "grafana.column.max",
                                 "grafana.column.avg", "grafana.column.points", "grafana.column.gaps")

    fun set(result: MetricResult, from: Instant, to: Instant, step: Duration) {
      val legends = dev.restudio.data.grafana.MetricSeries.legends(result.series)
      rows = result.series.mapIndexed { index, series ->
        val gaps = series.gaps(from, to, step)
        listOf(index, legends[index], series.last, series.min, series.max, series.average, series.points.size,
               if (gaps.isEmpty()) "" else DataBundle.message("grafana.gaps", gaps.size, gaps.sumOf { Duration.between(it.first, it.second).seconds } / 60))
      }
      fireTableDataChanged()
    }

    override fun getRowCount() = rows.size
    override fun getColumnCount() = columns.size
    override fun getColumnName(column: Int) = if (column == 0) "" else DataBundle.message(columns[column])
    override fun getValueAt(row: Int, column: Int): Any? = rows[row][column]
  }

  /** The color swatch of the series and the short numbers of the statistics. */
  private class SeriesRenderer : DefaultTableCellRenderer() {
    override fun getTableCellRendererComponent(table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int): Component {
      val text = when (value) {
        is Double -> MetricChart.format(value)
        null -> "-"
        else -> value.toString()
      }
      val component = super.getTableCellRendererComponent(table, if (column == 0) "■" else text, isSelected, hasFocus, row, column)
      // Each row has the color of its series in the chart.
      val series = table.model.getValueAt(table.convertRowIndexToModel(row), 0) as? Int
      if (!isSelected && series != null) component.foreground = MetricChart.color(series)
      horizontalAlignment = if (value is Number && column > 1) RIGHT else LEFT
      return component
    }
  }
}
