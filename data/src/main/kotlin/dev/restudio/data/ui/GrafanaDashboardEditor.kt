package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.grafana.Dashboard
import dev.restudio.data.grafana.DashboardPanel
import dev.restudio.data.grafana.DashboardVariable
import dev.restudio.data.grafana.GrafanaAnnotation
import dev.restudio.data.grafana.GrafanaDashboards
import dev.restudio.data.grafana.GrafanaSession
import dev.restudio.data.grafana.MetricSeries
import dev.restudio.data.grafana.PanelResult
import dev.restudio.data.grafana.ui.MetricChart
import dev.restudio.data.logs.TimeRange
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridLayout
import java.awt.LayoutManager
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * A Grafana dashboard: the panels in the grid of the dashboard, the variables, one time range for all panels, and the
 * annotations on the charts. A time series panel is a line chart, a stat or gauge panel shows its values, a table panel
 * a table, a text panel its text, and a logs panel the log lines. "Open in Query View" opens the query of a panel.
 */
class GrafanaDashboardEditor(project: Project, file: SourceFile) : SourceEditor(project, file) {
  private val uid = file.node!!.path.getValue(GrafanaSession.DASHBOARD)
  private val status = JBLabel().apply {
    border = JBUI.Borders.empty(4, 8)
    foreground = UIUtil.getContextHelpForeground()
  }
  private val range = ComboBox(DefaultComboBoxModel(TimeRange.PRESETS.map { it.seconds }.toTypedArray())).apply {
    selectedItem = 3600L
    renderer = textRenderer { seconds: Long -> DataBundle.message("grafana.range.last", TimeRange.shortName(seconds)) }
    getAccessibleContext().accessibleName = DataBundle.message("grafana.range.name")
  }
  private val variableBar = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0))
  private val grid = JPanel(DashboardLayout())
  private var dashboard: Dashboard? = null
  private val selected = LinkedHashMap<String, List<String>>()
  private val combos = HashMap<String, ComboBox<String>>()
  private var panels = 0

  init {
    val bar = toolbar("ReStudioGrafanaDashboard", listOf(
      action("data.editor.refresh", AllIcons.Actions.Refresh) { run() }.withShortcut(DataShortcut.REFRESH, content),
    ), grid)
    content.add(JPanel(BorderLayout()).apply {
      add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
        add(bar)
        add(range)
        add(status)
      }, BorderLayout.NORTH)
      add(variableBar, BorderLayout.CENTER)
    }, BorderLayout.NORTH)
    content.add(JBScrollPane(grid).apply { verticalScrollBar.unitIncrement = JBUI.scale(16) }, BorderLayout.CENTER)
    range.addActionListener { run() }
    load()
  }

  /** Reads the dashboard and the values of its variables, then runs the panels. */
  private fun load() {
    status.text = DataBundle.message("grafana.dashboard.loading")
    background({ session ->
      val grafana = session as? GrafanaSession ?: error("Not a Grafana connection")
      val model = grafana.dashboards.load(uid)
      val (from, to) = window()
      val values = LinkedHashMap(grafana.dashboards.defaults(model))
      val options = model.variables.filter { !it.hidden }.associate { variable ->
        variable.name to grafana.dashboards.options(model, variable, values, from, to)
      }
      Triple(model, values, options)
    }, failed = { e -> status.text = (e.message ?: e.javaClass.simpleName).lineSequence().first() }) { (model, values, options) ->
      // The dashboard is set after the range, so that the change of the range does not run the panels twice.
      selected.clear()
      selected.putAll(values)
      // The default range of the dashboard, such as now-6h, picks the nearest preset.
      val now = Instant.now()
      model.defaultRange?.let { TimeRange.parseTime(it, now) }?.let { start ->
        val seconds = now.epochSecond - start.epochSecond
        TimeRange.PRESETS.map { it.seconds }.firstOrNull { it >= seconds }?.let { preset -> range.selectedItem = preset }
      }
      dashboard = model
      buildVariables(model, options)
      run()
    }
  }

  private fun buildVariables(model: Dashboard, options: Map<String, List<String>>) {
    variableBar.removeAll()
    combos.clear()
    for (variable in model.variables.filter { !it.hidden }) {
      val values = (if (variable.includeAll) listOf(DashboardVariable.ALL) else emptyList()) + options[variable.name].orEmpty()
      val combo = ComboBox(DefaultComboBoxModel(values.toTypedArray())).apply {
        renderer = textRenderer { value: String -> if (value == DashboardVariable.ALL) DataBundle.message("grafana.variable.all") else value }
        getAccessibleContext().accessibleName = variable.label
        selectedItem = selected[variable.name]?.firstOrNull()?.takeIf { it in values } ?: values.firstOrNull()
        addActionListener {
          selected[variable.name] = listOfNotNull(selectedItem as? String)
          run()
        }
      }
      combos[variable.name] = combo
      variableBar.add(JBLabel(variable.label + ":"))
      variableBar.add(combo)
    }
    variableBar.border = if (combos.isEmpty()) JBUI.Borders.empty() else JBUI.Borders.empty(2, 8, 6, 8)
    variableBar.revalidate()
  }

  private fun window(): Pair<Instant, Instant> {
    val to = Instant.now()
    return to.minusSeconds(range.item ?: 3600L) to to
  }

  /** Runs all panels and the annotations of the range. */
  fun run() {
    val model = dashboard ?: return
    val (from, to) = window()
    status.text = DataBundle.message("grafana.running")
    val values = HashMap(selected)
    val started = System.nanoTime()
    background({ session ->
      val grafana = session as? GrafanaSession ?: error("Not a Grafana connection")
      val results = grafana.dashboards.run(model, values, from, to)
      val marks = runCatching { grafana.alerts.annotations(from, to).filter { it.dashboardUid == null || it.dashboardUid == model.uid } }.getOrDefault(emptyList())
      results to marks
    }, failed = { e -> status.text = (e.message ?: e.javaClass.simpleName).lineSequence().first() }) { (results, marks) ->
      show(model, results, marks, from, to)
      status.text = DataBundle.message("grafana.dashboard.status", results.size, (System.nanoTime() - started) / 1_000_000)
    }
  }

  private fun show(model: Dashboard, results: List<PanelResult>, marks: List<GrafanaAnnotation>, from: Instant, to: Instant) {
    grid.removeAll()
    val byId = results.associateBy { it.panel.id }
    for (panel in model.panels) {
      val view = if (panel.type == "row") rowHeader(panel) else panelView(panel, byId[panel.id], marks, from, to)
      grid.addPanel(view, panel)
    }
    panels = results.size
    grid.revalidate()
    grid.repaint()
  }

  private fun rowHeader(panel: DashboardPanel): JComponent = JBLabel(panel.title).apply {
    font = font.deriveFont(Font.BOLD, font.size2D + 2)
    border = JBUI.Borders.empty(8, 4, 2, 4)
  }

  private fun panelView(panel: DashboardPanel, result: PanelResult?, marks: List<GrafanaAnnotation>, from: Instant, to: Instant): JComponent {
    val title = JPanel(BorderLayout()).apply {
      isOpaque = false
      add(JBLabel(panel.title).apply {
        font = font.deriveFont(Font.BOLD)
        toolTipText = panel.description
      }, BorderLayout.CENTER)
      result?.queries?.firstOrNull()?.let { (source, query) ->
        add(ActionLink(DataBundle.message("grafana.panel.open.query")) {
          SourceFile.open(project, SourceTab.GRAFANA_QUERY, file.connectionId, file.connectionName,
                          DataNode(NodeKind.VIEW, panel.title, mapOf(GrafanaSession.DATASOURCE to source, GrafanaSession.QUERY to query)), panel.title)
        }, BorderLayout.EAST)
      }
    }
    val body: JComponent = when {
      result == null -> note(DataBundle.message("grafana.running"))
      result.error != null -> note(result.error, error = true)
      panel.type == "text" -> JBTextArea(panel.text.orEmpty()).apply {
        font = UIUtil.getLabelFont()
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        isOpaque = false
      }
      result.lines.isNotEmpty() || panel.type == "logs" -> table(listOf(DataBundle.message("grafana.column.time"), DataBundle.message("grafana.column.line")),
                                                                 result.lines.map { (time, line) -> listOf(time(time), line) })
      panel.type in setOf("stat", "gauge", "bargauge", "singlestat") -> stats(panel, result)
      panel.type == "table" -> seriesTable(result.series, panel.unit)
      result.series.isEmpty() -> note(result.note ?: DataBundle.message("grafana.chart.empty"))
      else -> JPanel(BorderLayout()).apply {
        isOpaque = false
        add(MetricChart().apply {
          show(result.series, from, to, dev.restudio.data.grafana.GrafanaApi.autoStep(from, to, 200))
          annotations = marks.map { it.time to (it.alert ?: it.text) }
        }, BorderLayout.CENTER)
        // The legend below the chart, as in Grafana.
        add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(10), 0)).apply {
          isOpaque = false
          result.legends.take(MAX_LEGEND).forEachIndexed { index, legend ->
            add(JBLabel(legend, com.intellij.util.ui.ColorIcon(JBUI.scale(9), MetricChart.color(index)), SwingConstants.LEFT))
          }
        }, BorderLayout.SOUTH)
      }
    }
    return JPanel(BorderLayout(0, JBUI.scale(4))).apply {
      border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 1), JBUI.Borders.empty(6))
      getAccessibleContext().accessibleName = DataBundle.message("grafana.panel.name", panel.title)
      add(title, BorderLayout.NORTH)
      add(body, BorderLayout.CENTER)
      result?.note?.takeIf { body !is JBLabel }?.let { add(note(it), BorderLayout.SOUTH) }
    }
  }

  /** The value of each series of a stat panel, large, with the unit of the panel. */
  private fun stats(panel: DashboardPanel, result: PanelResult): JComponent {
    if (result.series.isEmpty()) return note(result.note ?: DataBundle.message("grafana.chart.empty"))
    val values = result.series.take(MAX_STATS).mapIndexed { index, series ->
      val value = GrafanaDashboards.reduce(series, panel.reducer)
      JPanel(BorderLayout()).apply {
        isOpaque = false
        add(JBLabel(value?.let { GrafanaDashboards.formatUnit(it, panel.unit) } ?: "-", SwingConstants.CENTER).apply {
          font = font.deriveFont(Font.BOLD, JBUI.scaleFontSize(if (result.series.size == 1) 30f else 20f).toFloat())
          foreground = MetricChart.color(index)
        }, BorderLayout.CENTER)
        if (result.series.size > 1) add(JBLabel(result.legends.getOrElse(index) { series.title }, SwingConstants.CENTER).apply {
          foreground = UIUtil.getContextHelpForeground()
        }, BorderLayout.SOUTH)
      }
    }
    return JPanel(GridLayout(1, values.size, JBUI.scale(8), 0)).apply {
      isOpaque = false
      values.forEach(::add)
    }
  }

  /** The series of a table panel: one row for each series, with its labels and its last value. */
  private fun seriesTable(series: List<MetricSeries>, unit: String?): JComponent {
    val labels = series.flatMap { it.labels.keys }.distinct().filter { it != "__name__" }.sorted()
    val columns = labels + DataBundle.message("grafana.column.value")
    return table(columns, series.map { item -> labels.map { item.labels[it] } + (item.last?.let { GrafanaDashboards.formatUnit(it, unit) }) })
  }

  private fun table(columns: List<String>, rows: List<List<String?>>): JComponent {
    val view = ResultView()
    view.set(QueryResult.Table(columns, rows, false, 0))
    return JBScrollPane(view.table)
  }

  private fun note(text: String, error: Boolean = false) = JBLabel(text).apply {
    foreground = if (error) JBColor.RED else UIUtil.getContextHelpForeground()
    verticalAlignment = SwingConstants.TOP
  }

  private fun time(time: Instant) = TIME.format(time.atZone(ZoneId.systemDefault()))

  override val loadedRows: Int get() = panels

  override fun getPreferredFocusedComponent(): JComponent = grid

  /**
   * Places the panels in the grid of 24 columns of Grafana. A panel goes as high as the panels above its columns let
   * it, so the panels of a collapsed row, which this view shows open, do not cover the next rows.
   */
  private class DashboardLayout : LayoutManager {
    private val unit get() = JBUI.scale(32)
    private val gap get() = JBUI.scale(6)

    override fun addLayoutComponent(name: String?, comp: Component?) = Unit
    override fun removeLayoutComponent(comp: Component?) = Unit
    override fun preferredLayoutSize(parent: Container): Dimension = Dimension(JBUI.scale(600), place(parent, parent.width.coerceAtLeast(JBUI.scale(600)), apply = false))
    override fun minimumLayoutSize(parent: Container): Dimension = preferredLayoutSize(parent)
    override fun layoutContainer(parent: Container) {
      place(parent, parent.width, apply = true)
    }

    /** Places the children and gives the height. */
    private fun place(parent: Container, width: Int, apply: Boolean): Int {
      val panels = (parent as? JPanel)?.let { panel -> (0 until panel.componentCount).map { panel.getComponent(it) to cells[panel.getComponent(it)] } } ?: return 0
      val skyline = IntArray(24)
      var bottom = 0
      val column = (width - gap).toDouble() / 24
      for ((component, panel) in panels) {
        if (panel == null) continue
        val x = panel.x.coerceIn(0, 23)
        val w = panel.width.coerceIn(1, 24 - x)
        val h = if (panel.type == "row") 1 else panel.height.coerceAtLeast(2)
        val y = (x until x + w).maxOf { skyline[it] }
        for (i in x until x + w) skyline[i] = y + h
        bottom = maxOf(bottom, y + h)
        if (apply) component.setBounds((x * column).toInt() + gap, y * unit + gap, (w * column).toInt() - gap, h * unit - gap)
      }
      return bottom * unit + gap
    }

    companion object {
      /** The panel of each child, as the constraint of [Container.add]. */
      val cells = java.util.WeakHashMap<Component, DashboardPanel>()
    }
  }

  private fun JPanel.addPanel(component: JComponent, panel: DashboardPanel) {
    DashboardLayout.cells[component] = panel
    add(component)
  }

  companion object {
    private const val MAX_STATS = 6
    private const val MAX_LEGEND = 12
    private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
  }
}
