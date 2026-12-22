package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.api.QueryResult
import dev.restudio.data.grafana.AlertEvent
import dev.restudio.data.grafana.AlertRule
import dev.restudio.data.grafana.AlertSilence
import dev.restudio.data.grafana.GrafanaAnnotation
import dev.restudio.data.grafana.GrafanaSession
import dev.restudio.data.logs.TimeRange
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The alerting of a Grafana connection in tabs: the rules with their state, the firing and pending instances, the
 * state changes and the annotations of the time range, and the silences. The view only reads.
 */
class GrafanaAlertsEditor(project: Project, file: SourceFile) : SourceEditor(project, file) {
  private val status = JBLabel().apply {
    border = JBUI.Borders.empty(4, 8)
    foreground = UIUtil.getContextHelpForeground()
  }
  private val range = ComboBox(DefaultComboBoxModel(TimeRange.PRESETS.map { it.seconds }.toTypedArray())).apply {
    selectedItem = 86400L
    renderer = textRenderer { seconds: Long -> DataBundle.message("grafana.range.last", TimeRange.shortName(seconds)) }
    getAccessibleContext().accessibleName = DataBundle.message("grafana.range.name")
    addActionListener { load() }
  }
  private val ruleFilter = ComboBox(DefaultComboBoxModel(arrayOf(""))).apply {
    renderer = textRenderer { name: String -> name.ifEmpty { DataBundle.message("grafana.alerts.all.rules") } }
    getAccessibleContext().accessibleName = DataBundle.message("grafana.alerts.rule.filter")
    addActionListener { if (!filling) load() }
  }
  private var filling = false
  private val rules = ResultView()
  private val firing = ResultView()
  private val history = ResultView()
  private val silences = ResultView()
  private val annotations = ResultView()
  private val tabs = JBTabbedPane().apply {
    addTab(DataBundle.message("grafana.alerts.tab.rules"), JBScrollPane(rules.table))
    addTab(DataBundle.message("grafana.alerts.tab.firing"), JBScrollPane(firing.table))
    addTab(DataBundle.message("grafana.alerts.tab.history"), JBScrollPane(history.table))
    addTab(DataBundle.message("grafana.alerts.tab.silences"), JBScrollPane(silences.table))
    addTab(DataBundle.message("grafana.alerts.tab.annotations"), JBScrollPane(annotations.table))
  }

  init {
    rules.table.getAccessibleContext().accessibleName = DataBundle.message("grafana.alerts.tab.rules")
    firing.table.getAccessibleContext().accessibleName = DataBundle.message("grafana.alerts.tab.firing")
    history.table.getAccessibleContext().accessibleName = DataBundle.message("grafana.alerts.tab.history")
    val bar = toolbar("ReStudioGrafanaAlerts", listOf(
      action("data.editor.refresh", AllIcons.Actions.Refresh) { load() }.withShortcut(DataShortcut.REFRESH, content),
    ), tabs)
    content.add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
      add(bar)
      add(range)
      add(ruleFilter)
      add(status)
    }, BorderLayout.NORTH)
    content.add(tabs, BorderLayout.CENTER)
    load()
  }

  private fun load() {
    status.text = DataBundle.message("grafana.running")
    val to = Instant.now()
    val from = to.minusSeconds(range.item ?: 86400L)
    val rule = (ruleFilter.selectedItem as? String)?.takeIf { it.isNotEmpty() }
    background({ session ->
      val grafana = session as? GrafanaSession ?: error("Not a Grafana connection")
      val alerts = grafana.alerts
      Snapshot(alerts.rules(), runCatching { alerts.history(from, to, rule) }.getOrDefault(emptyList()),
               runCatching { alerts.silences() }.getOrDefault(emptyList()), runCatching { alerts.annotations(from, to) }.getOrDefault(emptyList()))
    }, failed = { e -> status.text = (e.message ?: e.javaClass.simpleName).lineSequence().first() }) { show(it) }
  }

  private class Snapshot(val rules: List<AlertRule>, val history: List<AlertEvent>, val silences: List<AlertSilence>, val annotations: List<GrafanaAnnotation>)

  private fun show(snapshot: Snapshot) {
    fun column(key: String) = DataBundle.message("grafana.alerts.column.$key")
    // The firing rules first, then pending, then the others.
    val order = listOf("firing", "pending", "error", "nodata", "recovering", "normal")
    val sorted = snapshot.rules.sortedWith(compareBy({ order.indexOf(it.state).let { i -> if (i < 0) order.size else i } }, { it.name.lowercase() }))
    rules.set(QueryResult.Table(
      listOf("state", "rule", "folder", "group", "source", "health", "instances", "last_evaluation", "query", "labels", "summary").map(::column),
      sorted.map { rule ->
        listOf(rule.state, rule.name, rule.folder, rule.group, rule.source, rule.health + (rule.error?.let { ": $it" } ?: ""),
               rule.instances.size.toString(), rule.lastEvaluation?.let(::time), rule.query, labels(rule.labels),
               rule.annotations["summary"] ?: rule.annotations["description"])
      }, false, 0))
    val active = sorted.flatMap { rule -> rule.instances.filter { it.state != "normal" }.map { rule to it } }
    firing.set(QueryResult.Table(listOf("state", "rule", "labels", "since", "value", "health", "error").map(::column),
                                 active.map { (rule, instance) ->
                                   listOf(instance.state, rule.name, labels(instance.labels), instance.activeAt?.let(::time),
                                          instance.value?.let { v -> v.toDoubleOrNull()?.let(dev.restudio.data.grafana.ui.MetricChart::format) ?: v }, rule.health,
                                          instance.error ?: rule.error)
                                 }, false, 0))
    history.set(QueryResult.Table(listOf("time", "rule", "from", "to", "error", "values", "details").map(::column),
                                  snapshot.history.map { event ->
                                    listOf(time(event.time), event.rule, event.previous, event.state, event.error,
                                           event.values.entries.joinToString(", ") { (key, value) -> "$key=${dev.restudio.data.grafana.ui.MetricChart.format(value)}" }, event.text)
                                  }, false, 0))
    // The rule filter keeps its choice and lists the rules of the connection.
    filling = true
    val chosen = ruleFilter.selectedItem as? String
    ruleFilter.model = DefaultComboBoxModel((listOf("") + snapshot.rules.map { it.name }.distinct().sorted()).toTypedArray())
    ruleFilter.selectedItem = chosen?.takeIf { it.isEmpty() || snapshot.rules.any { r -> r.name == it } } ?: ""
    filling = false
    silences.set(QueryResult.Table(listOf("state", "matchers", "starts", "ends", "created_by", "comment").map(::column),
                                   snapshot.silences.map { listOf(it.state, it.matchers, it.startsAt?.let(::time), it.endsAt?.let(::time), it.createdBy, it.comment) },
                                   false, 0))
    annotations.set(QueryResult.Table(listOf("time", "text", "tags", "dashboard").map(::column),
                                      snapshot.annotations.map { listOf(time(it.time), it.text, it.tags.joinToString(", "), it.dashboardUid) }, false, 0))
    tabs.setTitleAt(1, DataBundle.message("grafana.alerts.tab.firing") + " (${active.size})")
    status.text = DataBundle.message("grafana.alerts.status", snapshot.rules.size, active.count { it.second.state == "firing" }, snapshot.history.size)
  }

  private fun labels(labels: Map<String, String>) = labels.entries.joinToString(", ") { (key, value) -> "$key=$value" }

  private fun time(time: Instant) = TIME.format(time.atZone(ZoneId.systemDefault()))

  override val loadedRows: Int get() = rules.model.rowCount

  override fun getPreferredFocusedComponent(): JComponent = tabs

  companion object {
    private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
  }
}
