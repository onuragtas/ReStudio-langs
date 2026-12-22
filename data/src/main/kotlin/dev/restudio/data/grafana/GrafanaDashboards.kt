package dev.restudio.data.grafana

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import dev.restudio.data.DataBundle
import java.time.Duration
import java.time.Instant

/** A folder of Grafana. [parentUid] is null for a folder at the top. */
data class GrafanaFolder(val uid: String, val title: String, val parentUid: String?)

/** A dashboard in the search of Grafana. [folderUid] is null for a dashboard at the top. */
data class DashboardRef(val uid: String, val title: String, val folderUid: String?, val folderTitle: String?, val tags: List<String>)

/**
 * A template variable of a dashboard. [current] holds the selected values; [ALL] stands for "All". The [options] of a
 * query variable come from its data source when the view or a tool resolves them.
 */
data class DashboardVariable(
  val name: String,
  val label: String,
  val type: String,
  val query: String,
  val datasourceUid: String?,
  val options: List<String>,
  val current: List<String>,
  val multi: Boolean,
  val includeAll: Boolean,
  val allValue: String?,
  val regex: String?,
  val hidden: Boolean,
) {
  companion object {
    const val ALL = "\$__all"
  }
}

/** A query of a panel. [datasourceUid] is null when the panel gives the data source. */
data class DashboardTarget(val refId: String, val expression: String, val legend: String?, val instant: Boolean, val datasourceUid: String?, val hidden: Boolean)

/**
 * A panel of a dashboard, with its place in the grid of 24 columns. [row] is the title of the row that holds it. A
 * text panel has [text]. [reducer] is the calculation of a stat panel, for example lastNotNull or mean.
 */
data class DashboardPanel(
  val id: Int,
  val title: String,
  val type: String,
  val x: Int,
  val y: Int,
  val width: Int,
  val height: Int,
  val row: String?,
  val datasourceUid: String?,
  val targets: List<DashboardTarget>,
  val unit: String?,
  val reducer: String,
  val text: String?,
  val description: String?,
  val interval: String?,
)

data class Dashboard(val uid: String, val title: String, val folderTitle: String?, val panels: List<DashboardPanel>, val variables: List<DashboardVariable>, val defaultRange: String?)

/** The result of one panel: series for the charts and stats, a table, log lines, or an error. */
data class PanelResult(
  val panel: DashboardPanel,
  val series: List<MetricSeries> = emptyList(),
  val legends: List<String> = emptyList(),
  val lines: List<Pair<Instant, String>> = emptyList(),
  val error: String? = null,
  val note: String? = null,
  /** The data source uid and the query of each target, with the variables in it, for the metric view. */
  val queries: List<Pair<String, String>> = emptyList(),
)

/** The dashboards of a Grafana connection: the folders, the dashboard model, the variables and the panel queries. */
class GrafanaDashboards(private val api: GrafanaApi) {
  fun folders(): List<GrafanaFolder> = (api.get("/api/search?type=dash-folder&limit=5000") as? JsonArray).orEmpty().mapNotNull { item ->
    val obj = item as? JsonObject ?: return@mapNotNull null
    GrafanaFolder(text(obj, "uid") ?: return@mapNotNull null, text(obj, "title").orEmpty(), text(obj, "folderUid"))
  }.sortedBy { it.title.lowercase() }

  /** The dashboards whose title contains [query], or all dashboards. */
  fun list(query: String? = null): List<DashboardRef> {
    val filter = query?.takeIf { it.isNotBlank() }?.let { "&query=" + GrafanaApi.encode(it) }.orEmpty()
    return (api.get("/api/search?type=dash-db&limit=5000$filter") as? JsonArray).orEmpty().mapNotNull { item ->
      val obj = item as? JsonObject ?: return@mapNotNull null
      DashboardRef(text(obj, "uid") ?: return@mapNotNull null, text(obj, "title").orEmpty(), text(obj, "folderUid"), text(obj, "folderTitle"),
                   obj.getAsJsonArray("tags")?.map { it.asString }.orEmpty())
    }.sortedBy { it.title.lowercase() }
  }

  /** The dashboard with the uid or the exact title [idOrTitle]. */
  fun find(idOrTitle: String): DashboardRef {
    val all = list()
    return all.firstOrNull { it.uid == idOrTitle } ?: all.firstOrNull { it.title.equals(idOrTitle, ignoreCase = true) }
           ?: all.singleOrNull { it.title.contains(idOrTitle, ignoreCase = true) }
           ?: throw IllegalArgumentException(DataBundle.message("grafana.error.dashboard", idOrTitle))
  }

  /**
   * The model of the dashboard [uid]. A dashboard of the new schema (v2) is not in the old API, so the call then reads
   * the v1 form of the dashboard API of Grafana 12 and later, which converts it.
   */
  fun load(uid: String): Dashboard {
    val answer = runCatching { api.get("/api/dashboards/uid/${GrafanaApi.encode(uid)}").asJsonObject }.getOrElse { first ->
      runCatching { api.get("/apis/dashboard.grafana.app/v1beta1/namespaces/default/dashboards/${GrafanaApi.encode(uid)}").asJsonObject }
        .map { JsonObject().apply { add("dashboard", it.getAsJsonObject("spec")) } }
        .getOrElse { throw first }
    }
    return parse(answer.getAsJsonObject("dashboard"), answer.getAsJsonObject("meta")?.let { text(it, "folderTitle") })
  }

  /** The values that [variable] can take. A query variable asks its data source; the other kinds have fixed options. */
  fun options(dashboard: Dashboard, variable: DashboardVariable, selected: Map<String, List<String>>, from: Instant, to: Instant): List<String> {
    val values = when (variable.type) {
      "query" -> runCatching { queryOptions(dashboard, variable, selected, from, to) }.getOrDefault(variable.options)
      "datasource" -> api.datasources().filter { it.type == variable.query }.map { it.name }
      else -> variable.options
    }
    return filter(values.distinct(), variable.regex)
  }

  private fun queryOptions(dashboard: Dashboard, variable: DashboardVariable, selected: Map<String, List<String>>, from: Instant, to: Instant): List<String> {
    val source = datasource(variable.datasourceUid, dashboard, selected) ?: return variable.options
    if (source.family != GrafanaDatasource.Family.METRICS) return variable.options
    val query = interpolate(variable.query, dashboard, selected, from, to, GrafanaApi.autoStep(from, to))
    labelValues.matchEntire(query.trim())?.let { match ->
      val (selector, label) = if (match.groupValues[2].isEmpty()) "" to match.groupValues[1].trim() else match.groupValues[1].trim() to match.groupValues[2].trim()
      return api.labelValues(source, label, selector.ifEmpty { null })
    }
    metrics.matchEntire(query.trim())?.let { match ->
      val pattern = Regex(match.groupValues[1].trim())
      return api.metricNames(source, null).filter { pattern.containsMatchIn(it) }
    }
    queryResult.matchEntire(query.trim())?.let { match ->
      return api.instantQuery(source, match.groupValues[1], to).series.map { series -> "${series.title} ${series.last?.let(::plain) ?: ""} ${series.points.lastOrNull()?.time?.toEpochMilli() ?: ""}".trim() }
    }
    return variable.options
  }

  /** The values of each variable: the selection of the user, or else the current values of the dashboard. */
  fun defaults(dashboard: Dashboard): Map<String, List<String>> = dashboard.variables.associate { it.name to it.current }

  /** Runs the panels of [dashboard], or only [panels] when it is not empty. */
  fun run(dashboard: Dashboard, selected: Map<String, List<String>>, from: Instant, to: Instant, panels: Collection<Int> = emptyList()): List<PanelResult> {
    val resolved = resolveAll(dashboard, selected, from, to)
    return dashboard.panels.filter { it.type != "row" && (panels.isEmpty() || it.id in panels) }.map { panel ->
      runCatching { runPanel(dashboard, panel, resolved, from, to) }.getOrElse { PanelResult(panel, error = it.message ?: it.javaClass.simpleName) }
    }
  }

  /** The selected values, with "All" made into the list of the options, so that a query gets real values. */
  private fun resolveAll(dashboard: Dashboard, selected: Map<String, List<String>>, from: Instant, to: Instant): Map<String, List<String>> {
    val result = LinkedHashMap(defaults(dashboard) + selected)
    for (variable in dashboard.variables) {
      val values = result[variable.name].orEmpty()
      if (values == listOf(DashboardVariable.ALL) || values.isEmpty() && variable.type == "query") {
        val options = runCatching { options(dashboard, variable, result, from, to) }.getOrDefault(variable.options)
        result[variable.name] = if (values.isEmpty()) options.take(1) else listOf(DashboardVariable.ALL) + options
      }
    }
    return result
  }

  private fun runPanel(dashboard: Dashboard, panel: DashboardPanel, values: Map<String, List<String>>, from: Instant, to: Instant): PanelResult {
    if (panel.type == "text") return PanelResult(panel)
    val targets = panel.targets.filter { !it.hidden && it.expression.isNotBlank() }
    if (targets.isEmpty()) return PanelResult(panel, note = DataBundle.message("grafana.panel.no.query"))
    val step = maxOf(GrafanaApi.autoStep(from, to, 200), panel.interval?.let { parseDuration(interpolate(it, dashboard, values, from, to, Duration.ofSeconds(15))) } ?: Duration.ZERO)
    val series = mutableListOf<MetricSeries>()
    val legends = mutableListOf<String>()
    val lines = mutableListOf<Pair<Instant, String>>()
    val notes = mutableListOf<String>()
    val queries = mutableListOf<Pair<String, String>>()
    for (target in targets) {
      val source = datasource(target.datasourceUid ?: panel.datasourceUid, dashboard, values)
      if (source == null || source.family == GrafanaDatasource.Family.OTHER) {
        notes += DataBundle.message("grafana.panel.unsupported.source", source?.type ?: (target.datasourceUid ?: panel.datasourceUid ?: "?"))
        continue
      }
      val expression = interpolate(target.expression, dashboard, values, from, to, step)
      val instant = target.instant || panel.type in INSTANT_TYPES
      queries += source.uid to expression
      if (source.family == GrafanaDatasource.Family.LOGS) {
        val answer = api.loki(source, if (instant) "/loki/api/v1/query?query=${GrafanaApi.encode(expression)}&time=${GrafanaLoki.nanos(to)}&limit=100"
                                      else "/loki/api/v1/query_range?query=${GrafanaApi.encode(expression)}&start=${GrafanaLoki.nanos(from)}&end=${GrafanaLoki.nanos(to)}&step=${step.seconds}&limit=100")
        if (answer.asJsonObject.getAsJsonObject("data")?.get("resultType")?.asString == "streams") {
          GrafanaLoki.records(answer).forEach { record -> lines += (record.time ?: to) to record.text(GrafanaLoki.LINE).orEmpty() }
          continue
        }
        GrafanaApi.parse(answer).series.forEach { item -> series += item; legends += legend(target.legend, item) }
        continue
      }
      val result = if (instant) api.instantQuery(source, expression, to) else api.rangeQuery(source, expression, from, to, step)
      result.series.forEach { item -> series += item; legends += legend(target.legend, item) }
    }
    // A panel without a legend format shows only the labels that differ, as the query view does.
    val shown = if (panel.targets.all { it.legend.isNullOrBlank() || it.legend == "__auto" }) MetricSeries.legends(series) else legends
    return PanelResult(panel, series, shown, lines.sortedByDescending { it.first }, note = notes.joinToString(" ").ifEmpty { null }, queries = queries)
  }

  private fun datasource(uidOrVariable: String?, dashboard: Dashboard, values: Map<String, List<String>>): GrafanaDatasource? {
    val all = api.datasources()
    val id = uidOrVariable?.let { interpolate(it, dashboard, values, Instant.EPOCH, Instant.EPOCH, Duration.ofSeconds(15)) }
    return when {
      id.isNullOrBlank() || id == "default" -> all.firstOrNull { it.isDefault } ?: all.firstOrNull { it.family == GrafanaDatasource.Family.METRICS }
      else -> all.firstOrNull { it.uid == id } ?: all.firstOrNull { it.name == id }
    }
  }

  companion object {
    /** The panels whose queries run at one time. */
    val INSTANT_TYPES = setOf("stat", "gauge", "bargauge", "singlestat", "table", "piechart")

    private val labelValues = Regex("""label_values\(\s*(.*?)\s*(?:,\s*([A-Za-z_][A-Za-z0-9_]*)\s*)?\)""")
    private val metrics = Regex("""metrics\((.*)\)""")
    private val queryResult = Regex("""query_result\((.*)\)""")

    private fun text(source: JsonObject, name: String): String? = source.get(name)?.takeIf { it is JsonPrimitive }?.asString

    private fun plain(value: Double) = if (value == Math.floor(value) && !value.isInfinite()) value.toLong().toString() else value.toString()

    /** Reads a dashboard model: the panels in the order of the grid, with the panels of collapsed rows, and the variables. */
    fun parse(model: JsonObject, folderTitle: String?): Dashboard {
      val panels = mutableListOf<DashboardPanel>()
      var row: String? = null
      val top = model.getAsJsonArray("panels").orEmpty().mapNotNull { it as? JsonObject }
      for (item in top.sortedWith(compareBy({ grid(it, "y") }, { grid(it, "x") }))) {
        if (text(item, "type") == "row") {
          row = text(item, "title")
          panels += panel(item, null)
          // A collapsed row keeps its panels inside it.
          item.getAsJsonArray("panels").orEmpty().mapNotNull { it as? JsonObject }.sortedWith(compareBy({ grid(it, "y") }, { grid(it, "x") }))
            .forEach { panels += panel(it, row) }
        }
        else panels += panel(item, row)
      }
      val variables = model.getAsJsonObject("templating")?.getAsJsonArray("list").orEmpty().mapNotNull { (it as? JsonObject)?.let(::variable) }
      val defaultRange = model.getAsJsonObject("time")?.let { text(it, "from") }
      return Dashboard(text(model, "uid").orEmpty(), text(model, "title").orEmpty(), folderTitle, panels, variables, defaultRange)
    }

    private fun grid(panel: JsonObject, name: String) = panel.getAsJsonObject("gridPos")?.get(name)?.asInt ?: 0

    private fun panel(item: JsonObject, row: String?): DashboardPanel {
      val gridPos = item.getAsJsonObject("gridPos")
      val datasource = datasourceUid(item.get("datasource"))
      val targets = item.getAsJsonArray("targets").orEmpty().mapNotNull { element ->
        val target = element as? JsonObject ?: return@mapNotNull null
        val expression = text(target, "expr") ?: text(target, "query") ?: text(target, "expression") ?: return@mapNotNull null
        DashboardTarget(text(target, "refId") ?: "A", expression, text(target, "legendFormat"),
                        target.get("instant")?.takeIf { it is JsonPrimitive }?.asBoolean == true || text(target, "format") == "table" && target.get("range")?.asBoolean != true,
                        datasourceUid(target.get("datasource")), target.get("hide")?.takeIf { it is JsonPrimitive }?.asBoolean == true)
      }
      val defaults = item.getAsJsonObject("fieldConfig")?.getAsJsonObject("defaults")
      val reducer = item.getAsJsonObject("options")?.getAsJsonObject("reduceOptions")?.getAsJsonArray("calcs")?.firstOrNull()?.asString ?: "lastNotNull"
      val content = item.getAsJsonObject("options")?.let { text(it, "content") } ?: text(item, "content")
      return DashboardPanel(item.get("id")?.asInt ?: 0, text(item, "title").orEmpty(), text(item, "type") ?: "graph",
                            gridPos?.get("x")?.asInt ?: 0, gridPos?.get("y")?.asInt ?: 0, gridPos?.get("w")?.asInt ?: 12, gridPos?.get("h")?.asInt ?: 8,
                            row, datasource, targets, defaults?.let { text(it, "unit") } ?: text(item, "format"), reducer, content, text(item, "description"),
                            text(item, "interval"))
    }

    /** The uid of a data source reference: an object with a uid, or the name or uid as text. */
    private fun datasourceUid(reference: JsonElement?): String? = when (reference) {
      is JsonObject -> text(reference, "uid")
      is JsonPrimitive -> reference.asString
      else -> null
    }?.takeIf { it.isNotBlank() && it != "-- Mixed --" }

    private fun variable(item: JsonObject): DashboardVariable? {
      val name = text(item, "name") ?: return null
      val type = text(item, "type") ?: "query"
      val query = when (val q = item.get("query")) {
        is JsonObject -> text(q, "query") ?: text(q, "expr") ?: text(item, "definition").orEmpty()
        is JsonPrimitive -> q.asString
        else -> text(item, "definition").orEmpty()
      }
      val options = item.getAsJsonArray("options").orEmpty().mapNotNull { (it as? JsonObject)?.get("value")?.let(::values)?.firstOrNull() }
        .filter { it != DashboardVariable.ALL }
        .ifEmpty { if (type == "custom" || type == "interval") query.split(',').map { it.substringAfter(" : ").trim() }.filter { it.isNotEmpty() } else emptyList() }
      val current = item.getAsJsonObject("current")?.get("value")?.let(::values).orEmpty()
        .ifEmpty { if (type == "constant" || type == "textbox") listOf(query) else emptyList() }
      return DashboardVariable(name, text(item, "label") ?: name, type, query, datasourceUid(item.get("datasource")), options, current,
                               item.get("multi")?.takeIf { it is JsonPrimitive }?.asBoolean == true,
                               item.get("includeAll")?.takeIf { it is JsonPrimitive }?.asBoolean == true,
                               text(item, "allValue")?.takeIf { it.isNotEmpty() }, text(item, "regex")?.takeIf { it.isNotEmpty() },
                               (item.get("hide")?.takeIf { it is JsonPrimitive }?.asInt ?: 0) == 2 || type == "constant")
    }

    private fun values(value: JsonElement): List<String> = when (value) {
      is JsonArray -> value.map { it.asString }
      is JsonPrimitive -> listOf(value.asString)
      else -> emptyList()
    }

    /** [values] that match the regex of a variable; a capture group gives the value. */
    fun filter(values: List<String>, regex: String?): List<String> {
      if (regex.isNullOrBlank()) return values
      // Grafana writes a regex as /pattern/ or /pattern/flags.
      val body = if (regex.startsWith("/") && regex.lastIndexOf('/') > 0) regex.substring(1, regex.lastIndexOf('/')) else regex
      val pattern = runCatching { Regex(body) }.getOrNull() ?: return values
      return values.mapNotNull { value -> pattern.find(value)?.let { if (it.groupValues.size > 1) it.groupValues[1] else value } }.distinct()
    }

    /**
     * [text] with the variables of [dashboard] and the built-in variables of Grafana in it: `$name`, `${name}`,
     * `${name:format}` and `[[name]]`. Several values or "All" become a regex group `(a|b)`, as Grafana does for
     * Prometheus. A variable with an "All" value uses it.
     */
    fun interpolate(text: String, dashboard: Dashboard, values: Map<String, List<String>>, from: Instant, to: Instant, step: Duration): String {
      val rangeSeconds = Duration.between(from, to).seconds
      val stepSeconds = step.seconds.coerceAtLeast(1)
      val builtins = mapOf(
        "__interval" to "${stepSeconds}s", "__interval_ms" to (stepSeconds * 1000).toString(), "interval" to "${stepSeconds}s",
        "__rate_interval" to "${maxOf(stepSeconds + 15, 60)}s", "__range" to "${rangeSeconds}s", "__range_s" to rangeSeconds.toString(),
        "__range_ms" to (rangeSeconds * 1000).toString(), "__from" to from.toEpochMilli().toString(), "__to" to to.toEpochMilli().toString(),
        "__dashboard" to dashboard.title,
      )
      val pattern = Regex("""\$\{([A-Za-z0-9_]+)(?::([A-Za-z]+))?}|\[\[([A-Za-z0-9_]+)(?::([A-Za-z]+))?]]|\$([A-Za-z0-9_]+)""")
      return pattern.replace(text) { match ->
        val name = match.groupValues[1].ifEmpty { match.groupValues[3] }.ifEmpty { match.groupValues[5] }
        val format = match.groupValues[2].ifEmpty { match.groupValues[4] }
        builtins[name]?.let { return@replace it }
        val variable = dashboard.variables.firstOrNull { it.name == name }
        val selected = values[name] ?: return@replace match.value
        val all = selected.firstOrNull() == DashboardVariable.ALL
        if (all && variable?.allValue != null) return@replace variable.allValue
        format(if (all) selected.drop(1) else selected, format, all)
      }
    }

    private fun format(values: List<String>, format: String, all: Boolean): String {
      fun escape(value: String) = value.replace(Regex("""[\\^$.|?*+()\[\]{}]"""), """\\$0""")
      return when (format.lowercase()) {
        "csv" -> values.joinToString(",")
        "pipe" -> values.joinToString("|")
        "raw", "text" -> values.joinToString(",")
        "json" -> values.joinToString(",", "[", "]") { "\"$it\"" }
        "singlequote" -> values.joinToString(",") { "'$it'" }
        "doublequote" -> values.joinToString(",") { "\"$it\"" }
        else -> when {
          all && values.isEmpty() -> ".*"
          values.size == 1 && !all -> if (format.equals("regex", true)) escape(values.single()) else values.single()
          else -> values.joinToString("|", "(", ")") { escape(it) }
        }
      }
    }

    /** The legend of [series] with the legend format of a target: `{{bank}}` becomes the value of the label. */
    fun legend(format: String?, series: MetricSeries): String {
      if (format.isNullOrBlank() || format == "__auto") return series.title
      return Regex("""\{\{\s*([A-Za-z0-9_]+)\s*}}""").replace(format) { series.labels[it.groupValues[1]].orEmpty() }
    }

    /** A duration of Grafana: 30s, 5m, 1h, 1d. A `>` before it, as in a minimum interval, is ignored. */
    fun parseDuration(text: String): Duration? {
      val match = Regex("""(\d+)(ms|s|m|h|d|w)""").matchEntire(text.trim().removePrefix(">")) ?: return null
      val amount = match.groupValues[1].toLong()
      return when (match.groupValues[2]) {
        "ms" -> Duration.ofMillis(amount)
        "s" -> Duration.ofSeconds(amount)
        "m" -> Duration.ofMinutes(amount)
        "h" -> Duration.ofHours(amount)
        "d" -> Duration.ofDays(amount)
        else -> Duration.ofDays(amount * 7)
      }
    }

    /** The value of a stat panel: [reducer] over the finite points of [series]. */
    fun reduce(series: MetricSeries, reducer: String): Double? {
      val values = series.points.map { it.value }.filter { it.isFinite() }
      if (values.isEmpty()) return null
      return when (reducer) {
        "mean" -> values.average()
        "max" -> values.max()
        "min" -> values.min()
        "sum" -> values.sum()
        "first", "firstNotNull" -> values.first()
        "count" -> values.size.toDouble()
        "range" -> values.max() - values.min()
        "delta", "diff" -> values.last() - values.first()
        else -> values.last()
      }
    }

    /** A value with the unit of a panel: seconds as ms or s, bytes in KiB, MiB or GiB, and percents. */
    fun formatUnit(value: Double, unit: String?): String {
      val number = dev.restudio.data.grafana.ui.MetricChart.format(value)
      return when (unit) {
        "s" -> when {
          kotlin.math.abs(value) < 1 && value != 0.0 -> dev.restudio.data.grafana.ui.MetricChart.format(value * 1000) + " ms"
          kotlin.math.abs(value) >= 3600 -> dev.restudio.data.grafana.ui.MetricChart.format(value / 3600) + " h"
          kotlin.math.abs(value) >= 60 -> dev.restudio.data.grafana.ui.MetricChart.format(value / 60) + " min"
          else -> "$number s"
        }
        "ms" -> if (kotlin.math.abs(value) >= 1000) dev.restudio.data.grafana.ui.MetricChart.format(value / 1000) + " s" else "$number ms"
        "bytes", "decbytes" -> {
          val base = if (unit == "bytes") 1024.0 else 1000.0
          val names = if (unit == "bytes") listOf("B", "KiB", "MiB", "GiB", "TiB") else listOf("B", "kB", "MB", "GB", "TB")
          var size = value
          var index = 0
          while (kotlin.math.abs(size) >= base && index < names.lastIndex) {
            size /= base
            index++
          }
          dev.restudio.data.grafana.ui.MetricChart.format(size) + " " + names[index]
        }
        "percent" -> "$number%"
        "percentunit" -> dev.restudio.data.grafana.ui.MetricChart.format(value * 100) + "%"
        "reqps" -> "$number req/s"
        "ops" -> "$number ops/s"
        else -> number
      }
    }

    private fun JsonArray?.orEmpty(): List<JsonElement> = this?.toList().orEmpty()
  }
}
