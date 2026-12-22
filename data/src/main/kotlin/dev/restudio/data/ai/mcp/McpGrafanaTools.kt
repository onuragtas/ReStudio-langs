package dev.restudio.data.ai.mcp

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import dev.restudio.data.ai.mcp.McpToolProvider.Companion.props
import dev.restudio.data.ai.mcp.McpToolProvider.Companion.schema
import dev.restudio.data.grafana.GrafanaApi
import dev.restudio.data.grafana.GrafanaDatasource
import dev.restudio.data.grafana.GrafanaLoki
import dev.restudio.data.grafana.GrafanaSession
import dev.restudio.data.grafana.MetricResult
import dev.restudio.data.logs.TimeRange
import java.time.Duration
import java.time.Instant

/**
 * The MCP tools of Grafana: the data sources, the metric names and the metric queries. A query goes through the data
 * source proxy of Grafana, so it works for Prometheus, VictoriaMetrics, Mimir and Thanos, and for the metric queries
 * of Loki. The tools only read. A series gives its statistics and its gaps, so a client sees whether a metric stopped.
 */
object McpGrafanaTools {
  val ALL = setOf("grafana_datasources", "grafana_metrics", "grafana_query", "grafana_dashboards", "grafana_dashboard", "grafana_alerts", "grafana_annotations")

  /** The tools that give only names, not values. */
  val NAME_TOOLS = setOf("grafana_datasources", "grafana_metrics", "grafana_dashboards")
  private const val MAX_EVENTS = 200
  private const val MAX_PANEL_POINTS = 200

  private const val DEFAULT_SERIES = 50
  private const val MAX_SERIES = 500
  private const val MAX_POINTS = 2000
  private const val MAX_NAMES = 1000

  fun definitions(tool: (String, String, JsonObject, Array<String>) -> JsonObject): List<JsonObject> {
    val connection = schema("string", "The id or the name of a Grafana connection.")
    val datasource = schema("string", "The uid or the name of a data source of grafana_datasources.")
    return listOf(
      tool("grafana_datasources", "Lists the data sources of a Grafana connection: the uid, the name, the type and the family " +
           "(metrics: Prometheus, VictoriaMetrics, Mimir or Thanos; logs: Loki). Use the logs ones with search_logs.",
           props("connection" to connection), arrayOf("connection")),
      tool("grafana_metrics", "Finds the metric names of a metrics data source, or the values of a label. Use it before " +
           "grafana_query when the metric name is not known.",
           props("connection" to connection, "datasource" to datasource,
                 "contains" to schema("string", "Only the metric names that contain this text, for example pos or jvm_memory."),
                 "label" to schema("string", "Gives the values of this label instead of the metric names, for example job or instance."),
                 "match" to schema("string", "With label: only the series that match this selector, for example up or {job=\"payment\"}.")),
           arrayOf("connection", "datasource")),
      tool("grafana_query", "Runs a PromQL or MetricsQL query (or a LogQL metric query on Loki) over a time range. Each series " +
           "gives its labels, its number of points, min, max, avg, the last value and the gaps: the times without points, " +
           "which show that the metric stopped. Use histogram_quantile for a percentile, for example " +
           "histogram_quantile(0.95, sum by (le) (rate(http_server_requests_seconds_bucket[5m]))). With instant, the query " +
           "runs at one time and gives one value for each series.",
           props("connection" to connection, "datasource" to datasource,
                 "query" to schema("string", "The PromQL, MetricsQL or LogQL metric query."),
                 "last" to schema("string", "The range up to now, such as 15m, 1h, 24h or 7d. The default is 1h."),
                 "from" to schema("string", "The start instead of last: an ISO time such as 2026-12-22T02:00:00Z, or now-6h."),
                 "to" to schema("string", "The end, with from. The default is now."),
                 "step" to schema("string", "The time between two points, such as 30s or 5m. The default gives about 300 points."),
                 "instant" to schema("boolean", "Runs the query at the end time only."),
                 "max_series" to schema("integer", "The number of series. The default is $DEFAULT_SERIES, the maximum $MAX_SERIES."),
                 "points" to schema("boolean", "Also gives the points of each series, at most $MAX_POINTS for each.")),
           arrayOf("connection", "datasource", "query")),
      tool("grafana_dashboards", "Lists the Grafana dashboards with their uid, title, folder and tags.",
           props("connection" to connection, "query" to schema("string", "Only the dashboards whose title contains this text.")),
           arrayOf("connection")),
      tool("grafana_dashboard", "Runs a Grafana dashboard as the dashboard page does: it fills in the variables and runs each panel " +
           "over the time range. A time series panel gives each series with its statistics and gaps, a stat panel its value " +
           "with the unit, a table panel its rows, a text panel its text and a logs panel its newest lines. It also gives the " +
           "variables with their values and options, and the annotations of the range, such as deploys.",
           props("connection" to connection, "dashboard" to schema("string", "The uid or the title of the dashboard."),
                 "variables" to JsonObject().apply {
                   addProperty("type", "object")
                   addProperty("description", "Values of the variables, such as {\"job\": \"payment\"} or {\"bank\": [\"a\", \"b\"]}. Use \"All\" for all values. " +
                               "The default is the saved value of the dashboard.")
                 },
                 "panels" to JsonObject().apply {
                   addProperty("type", "array")
                   add("items", schema("string", "A panel title or id."))
                   addProperty("description", "Only these panels. The default is all panels.")
                 },
                 "last" to schema("string", "The range up to now, such as 1h or 7d. The default is 1h."),
                 "from" to schema("string", "The start instead of last: an ISO time or now-6h."),
                 "to" to schema("string", "The end, with from."),
                 "points" to schema("boolean", "Also gives the points of each time series, at most $MAX_PANEL_POINTS for each, evenly spread.")),
           arrayOf("connection", "dashboard")),
      tool("grafana_alerts", "Gives the alert rules of Grafana and of the data sources with a ruler: the state (firing, pending, normal), " +
           "the health, the query and the instances that fire. It also gives the state changes of the alerts over the range and " +
           "the silences. Use it to see which alerts fired at night and when they ended.",
           props("connection" to connection,
                 "state" to schema("string", "Only the rules in this state: firing, pending, normal, error or nodata. The default is all."),
                 "rule" to schema("string", "Only the rules whose name contains this text. With the exact name of a rule, the state history " +
                                           "also comes from the state history API of the rule, which works when Grafana keeps the history in Loki."),
                 "errors" to schema("boolean", "Only the state changes to or from an error, such as a failed query. Each gives the error text."),
                 "last" to schema("string", "The range of the state changes, such as 12h or 7d. The default is 24h."),
                 "from" to schema("string", "The start of the state changes instead of last."),
                 "to" to schema("string", "The end, with from.")),
           arrayOf("connection")),
      tool("grafana_annotations", "Gives the annotations of Grafana over a range: deploys and other marks, with their tags and dashboard.",
           props("connection" to connection, "dashboard" to schema("string", "Only the annotations of this dashboard uid or title."),
                 "tags" to JsonObject().apply {
                   addProperty("type", "array")
                   add("items", schema("string", "A tag."))
                   addProperty("description", "Only the annotations with all these tags.")
                 },
                 "last" to schema("string", "The range up to now. The default is 24h."),
                 "from" to schema("string", "The start instead of last."), "to" to schema("string", "The end, with from.")),
           arrayOf("connection")),
    )
  }

  fun call(name: String, session: GrafanaSession, arguments: JsonObject): JsonElement {
    val api = session.api
    return when (name) {
      "grafana_datasources" -> JsonObject().apply {
        add("datasources", JsonArray().apply {
          api.datasources().forEach { source ->
            add(JsonObject().apply {
              addProperty("uid", source.uid)
              addProperty("name", source.name)
              addProperty("type", source.type)
              addProperty("family", source.family.name.lowercase())
              if (source.isDefault) addProperty("default", true)
            })
          }
        })
      }
      "grafana_metrics" -> {
        val source = datasource(api, arguments)
        val label = McpToolProvider.text(arguments, "label")
        val names = if (label != null) api.labelValues(source, label, McpToolProvider.text(arguments, "match"))
                    else api.metricNames(source, McpToolProvider.text(arguments, "contains"))
        JsonObject().apply {
          addProperty(if (label != null) "label" else "kind", label ?: "metric names")
          addProperty("total", names.size)
          add("values", JsonArray().apply { names.take(MAX_NAMES).forEach(::add) })
          if (names.size > MAX_NAMES) addProperty("note", "Only the first $MAX_NAMES values. Use contains or match to narrow the list.")
        }
      }
      "grafana_query" -> query(api, arguments)
      "grafana_dashboards" -> dashboards(session, arguments)
      "grafana_dashboard" -> dashboard(session, arguments)
      "grafana_alerts" -> alerts(session, arguments)
      "grafana_annotations" -> annotations(session, arguments)
      else -> throw McpToolError("Unknown tool: $name")
    }
  }

  private fun dashboards(session: GrafanaSession, arguments: JsonObject): JsonElement = JsonObject().apply {
    val list = session.dashboards.list(McpToolProvider.text(arguments, "query"))
    addProperty("total", list.size)
    add("dashboards", JsonArray().apply {
      list.take(MAX_NAMES).forEach { board ->
        add(JsonObject().apply {
          addProperty("uid", board.uid)
          addProperty("title", board.title)
          board.folderTitle?.let { addProperty("folder", it) }
          if (board.tags.isNotEmpty()) add("tags", JsonArray().apply { board.tags.forEach(::add) })
        })
      }
    })
  }

  private fun dashboard(session: GrafanaSession, arguments: JsonObject): JsonElement {
    val id = McpToolProvider.text(arguments, "dashboard") ?: throw McpToolError("Give the dashboard. Call grafana_dashboards.")
    val ref = runCatching { session.dashboards.find(id) }.getOrElse { throw McpToolError(it.message ?: "No dashboard \"$id\".") }
    val model = session.dashboards.load(ref.uid)
    val (from, to) = range(arguments, Instant.now())
    val given = arguments.getAsJsonObject("variables")?.entrySet()?.associate { (name, value) ->
      val values = if (value.isJsonArray) value.asJsonArray.map { it.asString } else listOf(value.asString)
      name to values.map { if (it.equals("All", ignoreCase = true)) dev.restudio.data.grafana.DashboardVariable.ALL else it }
    }.orEmpty()
    val unknown = given.keys - model.variables.map { it.name }.toSet()
    if (unknown.isNotEmpty()) throw McpToolError("The dashboard has no variable ${unknown.joinToString()}. Its variables are: ${model.variables.joinToString { it.name }}.")
    val wanted = arguments.getAsJsonArray("panels")?.map { it.asString }.orEmpty()
    val ids = if (wanted.isEmpty()) emptyList() else model.panels.filter { panel -> wanted.any { it == panel.id.toString() || it.equals(panel.title, ignoreCase = true) } }.map { it.id }
    if (wanted.isNotEmpty() && ids.isEmpty()) throw McpToolError("No panel ${wanted.joinToString()}. The panels are: ${model.panels.filter { it.type != "row" }.joinToString { it.title }}.")
    val selected = session.dashboards.defaults(model) + given
    val results = session.dashboards.run(model, selected, from, to, ids)
    val step = GrafanaApi.autoStep(from, to, 200)
    val marks = runCatching { session.alerts.annotations(from, to).filter { it.dashboardUid == null || it.dashboardUid == model.uid } }.getOrDefault(emptyList())
    return JsonObject().apply {
      addProperty("uid", model.uid)
      addProperty("title", model.title)
      model.folderTitle?.let { addProperty("folder", it) }
      addProperty("from", from.toString())
      addProperty("to", to.toString())
      add("variables", JsonArray().apply {
        model.variables.filter { !it.hidden }.forEach { variable ->
          add(JsonObject().apply {
            addProperty("name", variable.name)
            add("value", JsonArray().apply { selected[variable.name].orEmpty().forEach { add(if (it == dev.restudio.data.grafana.DashboardVariable.ALL) "All" else it) } })
            val options = runCatching { session.dashboards.options(model, variable, selected, from, to) }.getOrDefault(variable.options)
            add("options", JsonArray().apply { options.take(50).forEach(::add) })
          })
        }
      })
      val points = arguments.get("points")?.asBoolean == true
      add("panels", JsonArray().apply {
        results.forEach { result -> add(panel(result, from, to, step, points)) }
      })
      add("annotations", JsonArray().apply {
        marks.take(MAX_EVENTS).forEach { mark -> add(annotation(mark)) }
      })
    }
  }

  private fun panel(result: dev.restudio.data.grafana.PanelResult, from: Instant, to: Instant, step: Duration, points: Boolean): JsonObject = JsonObject().apply {
    val panel = result.panel
    addProperty("id", panel.id)
    addProperty("title", panel.title)
    addProperty("type", panel.type)
    panel.row?.let { addProperty("row", it) }
    panel.unit?.let { addProperty("unit", it) }
    result.error?.let { addProperty("error", it) }
    result.note?.let { addProperty("note", it) }
    if (result.queries.isNotEmpty()) add("queries", JsonArray().apply { result.queries.forEach { add(it.second) } })
    panel.text?.takeIf { panel.type == "text" }?.let { addProperty("text", it) }
    if (result.lines.isNotEmpty()) add("lines", JsonArray().apply {
      result.lines.take(50).forEach { (time, line) -> add(JsonArray().apply { add(time.toString()); add(line.take(McpStoreTools.MAX_VALUE_TEXT)) }) }
    })
    if (result.series.isEmpty()) return@apply
    val stat = panel.type in dev.restudio.data.grafana.GrafanaDashboards.INSTANT_TYPES
    add("series", JsonArray().apply {
      result.series.take(DEFAULT_SERIES).forEachIndexed { index, series ->
        add(JsonObject().apply {
          addProperty("legend", result.legends.getOrElse(index) { series.title })
          if (stat) {
            dev.restudio.data.grafana.GrafanaDashboards.reduce(series, panel.reducer)?.let { value ->
              addProperty("value", value)
              addProperty("display", dev.restudio.data.grafana.GrafanaDashboards.formatUnit(value, panel.unit))
            }
            if (panel.type == "table") add("labels", JsonObject().apply { series.labels.forEach(::addProperty) })
            return@apply
          }
          addProperty("points", series.points.size)
          series.min?.let { addProperty("min", it) }
          series.max?.let { addProperty("max", it) }
          series.average?.let { addProperty("avg", it) }
          series.last?.let { addProperty("last", it) }
          if (points) add("values", JsonArray().apply {
            // Every n-th point, so that a long range stays short.
            val every = (series.points.size + MAX_PANEL_POINTS - 1) / MAX_PANEL_POINTS
            series.points.filterIndexed { index, _ -> index % every.coerceAtLeast(1) == 0 }.forEach { point ->
              add(JsonArray().apply {
                add(point.time.toString())
                add(point.value)
              })
            }
          })
          add("gaps", JsonArray().apply {
            series.gaps(from, to, step).forEach { (start, end) ->
              add(JsonObject().apply {
                addProperty("from", start.toString())
                addProperty("to", end.toString())
                addProperty("seconds", Duration.between(start, end).seconds)
              })
            }
          })
        })
      }
    })
    if (result.series.size > DEFAULT_SERIES) addProperty("series_total", result.series.size)
  }

  private fun alerts(session: GrafanaSession, arguments: JsonObject): JsonElement {
    val state = McpToolProvider.text(arguments, "state")?.lowercase()
    val name = McpToolProvider.text(arguments, "rule")
    val (from, to) = range(arguments, Instant.now(), "24h")
    val rules = session.alerts.rules().filter { (state == null || it.state == state) && (name == null || it.name.contains(name, ignoreCase = true)) }
    val exact = name?.let { n -> rules.firstOrNull { it.name.equals(n, ignoreCase = true) }?.name }
    val onlyErrors = arguments.get("errors")?.asBoolean == true
    val history = runCatching { session.alerts.history(from, to, exact) }.getOrDefault(emptyList())
      .filter { name == null || it.rule.contains(name, ignoreCase = true) }
      .filter { !onlyErrors || it.error != null || it.state.contains("Error", ignoreCase = true) || it.previous.contains("Error", ignoreCase = true) }
    return JsonObject().apply {
      addProperty("rules_total", rules.size)
      addProperty("firing", rules.sumOf { rule -> rule.instances.count { it.state == "firing" } })
      add("rules", JsonArray().apply {
        rules.forEach { rule ->
          add(JsonObject().apply {
            addProperty("name", rule.name)
            addProperty("state", rule.state)
            addProperty("health", rule.health)
            addProperty("folder", rule.folder)
            addProperty("group", rule.group)
            addProperty("source", rule.source)
            addProperty("query", rule.query)
            rule.lastEvaluation?.let { addProperty("last_evaluation", it.toString()) }
            rule.error?.let { addProperty("error", it) }
            if (rule.labels.isNotEmpty()) add("labels", JsonObject().apply { rule.labels.forEach(::addProperty) })
            if (rule.annotations.isNotEmpty()) add("annotations", JsonObject().apply { rule.annotations.forEach(::addProperty) })
            val active = rule.instances.filter { it.state != "normal" }
            if (active.isNotEmpty()) add("instances", JsonArray().apply {
              active.take(DEFAULT_SERIES).forEach { instance ->
                add(JsonObject().apply {
                  addProperty("state", instance.state)
                  add("labels", JsonObject().apply { instance.labels.forEach(::addProperty) })
                  instance.activeAt?.let { addProperty("since", it.toString()) }
                  instance.value?.let { addProperty("value", it) }
                  instance.error?.let { addProperty("error", it) }
                })
              }
            })
          })
        }
      })
      addProperty("history_from", from.toString())
      addProperty("history_to", to.toString())
      add("history", JsonArray().apply {
        history.take(MAX_EVENTS).forEach { event ->
          add(JsonObject().apply {
            addProperty("time", event.time.toString())
            addProperty("rule", event.rule)
            addProperty("from", event.previous)
            addProperty("to", event.state)
            event.error?.let { addProperty("error", it) }
            if (event.values.isNotEmpty()) add("values", JsonObject().apply { event.values.forEach(::addProperty) })
            addProperty("details", event.text.take(500))
          })
        }
      })
      if (history.size > MAX_EVENTS) addProperty("history_note", "Only the newest $MAX_EVENTS of ${history.size} changes. Use a shorter range or rule.")
      add("silences", JsonArray().apply {
        runCatching { session.alerts.silences() }.getOrDefault(emptyList()).filter { it.state != "expired" }.forEach { silence ->
          add(JsonObject().apply {
            addProperty("state", silence.state)
            addProperty("matchers", silence.matchers)
            silence.endsAt?.let { addProperty("ends", it.toString()) }
            addProperty("created_by", silence.createdBy)
            addProperty("comment", silence.comment)
          })
        }
      })
    }
  }

  private fun annotations(session: GrafanaSession, arguments: JsonObject): JsonElement {
    val (from, to) = range(arguments, Instant.now(), "24h")
    val board = McpToolProvider.text(arguments, "dashboard")?.let { id ->
      runCatching { session.dashboards.find(id).uid }.getOrElse { throw McpToolError(it.message ?: "No dashboard \"$id\".") }
    }
    val tags = arguments.getAsJsonArray("tags")?.map { it.asString }.orEmpty()
    val marks = session.alerts.annotations(from, to, board, tags)
    return JsonObject().apply {
      addProperty("from", from.toString())
      addProperty("to", to.toString())
      addProperty("total", marks.size)
      add("annotations", JsonArray().apply { marks.take(MAX_EVENTS).forEach { add(annotation(it)) } })
    }
  }

  private fun annotation(mark: dev.restudio.data.grafana.GrafanaAnnotation) = JsonObject().apply {
    addProperty("time", mark.time.toString())
    mark.end?.let { addProperty("end", it.toString()) }
    addProperty("text", mark.text.take(500))
    if (mark.tags.isNotEmpty()) add("tags", JsonArray().apply { mark.tags.forEach(::add) })
    mark.dashboardUid?.let { addProperty("dashboard", it) }
  }

  private fun datasource(api: GrafanaApi, arguments: JsonObject): GrafanaDatasource {
    val id = McpToolProvider.text(arguments, "datasource") ?: throw McpToolError("Give the datasource. Call grafana_datasources.")
    return runCatching { api.datasource(id) }.getOrElse { throw McpToolError(it.message ?: "No data source \"$id\".") }
  }

  private fun query(api: GrafanaApi, arguments: JsonObject): JsonElement {
    val source = datasource(api, arguments)
    val expression = McpToolProvider.text(arguments, "query") ?: throw McpToolError("Give the query.")
    val now = Instant.now()
    val (from, to) = range(arguments, now)
    val instant = arguments.get("instant")?.asBoolean == true
    val step = McpToolProvider.text(arguments, "step")?.let { duration(it) ?: throw McpToolError("A step is a number and a unit, such as 30s or 5m.") }
               ?: GrafanaApi.autoStep(from, to)
    if (source.family == GrafanaDatasource.Family.OTHER) {
      throw McpToolError("The data source \"${source.name}\" is ${source.type}. grafana_query reads Prometheus, VictoriaMetrics, Mimir, Thanos and Loki data sources.")
    }
    val result = runCatching { api.query(source, expression, from, to, step, instant) }.getOrElse { e ->
      if (e is IllegalArgumentException) throw McpToolError("This is a log query. Use search_logs with the stream \"${source.name}\", or a metric query such as count_over_time.")
      throw e
    }
    val limit = (arguments.get("max_series")?.asInt ?: DEFAULT_SERIES).coerceIn(1, MAX_SERIES)
    val withPoints = arguments.get("points")?.asBoolean == true
    return JsonObject().apply {
      addProperty("datasource", source.name)
      addProperty("query", expression)
      addProperty("from", from.toString())
      addProperty("to", to.toString())
      if (!instant) addProperty("step", "${step.seconds}s")
      addProperty("result_type", result.type)
      addProperty("series_total", result.series.size)
      if (result.series.size > limit) addProperty("note", "Only the first $limit series. Use max_series, or aggregate with sum by (...).")
      if (result.warnings.isNotEmpty()) add("warnings", JsonArray().apply { result.warnings.forEach(::add) })
      add("series", JsonArray().apply {
        result.series.take(limit).forEach { series ->
          add(JsonObject().apply {
            add("labels", JsonObject().apply { series.labels.forEach(::addProperty) })
            if (instant || result.type != "matrix") {
              series.last?.let { addProperty("value", it) }
              return@apply
            }
            addProperty("points", series.points.size)
            series.min?.let { addProperty("min", it) }
            series.max?.let { addProperty("max", it) }
            series.average?.let { addProperty("avg", it) }
            series.last?.let { addProperty("last", it) }
            series.points.firstOrNull()?.let { addProperty("first_time", it.time.toString()) }
            series.points.lastOrNull()?.let { addProperty("last_time", it.time.toString()) }
            val gaps = series.gaps(from, to, step)
            add("gaps", JsonArray().apply {
              gaps.forEach { (start, end) ->
                add(JsonObject().apply {
                  addProperty("from", start.toString())
                  addProperty("to", end.toString())
                  addProperty("seconds", Duration.between(start, end).seconds)
                })
              }
            })
            if (withPoints) add("values", JsonArray().apply {
              series.points.takeLast(MAX_POINTS).forEach { point ->
                add(JsonArray().apply {
                  add(point.time.toString())
                  add(point.value)
                })
              }
            })
          })
        }
      })
    }
  }

  /** The time range of [arguments]: last, or from and to. */
  fun range(arguments: JsonObject, now: Instant, default: String = "1h"): Pair<Instant, Instant> {
    val fromText = McpToolProvider.text(arguments, "from")
    if (fromText != null) {
      val from = TimeRange.parseTime(fromText, now) ?: throw McpToolError("Cannot read the time \"$fromText\". Use an ISO time or now-6h.")
      val to = McpToolProvider.text(arguments, "to")?.let { TimeRange.parseTime(it, now) ?: throw McpToolError("Cannot read the time \"$it\".") } ?: now
      if (!from.isBefore(to)) throw McpToolError("from must be before to.")
      return from to to
    }
    val last = McpToolProvider.text(arguments, "last") ?: default
    val length = duration(last) ?: throw McpToolError("last is a number and a unit, such as 15m, 1h or 7d.")
    return now.minus(length) to now
  }

  /** A duration such as 30s, 5m, 2h, 7d or 1w. */
  fun duration(text: String): Duration? {
    val match = Regex("""(\d+)\s*([smhdw])""").matchEntire(text.trim().lowercase()) ?: return null
    val amount = match.groupValues[1].toLong()
    return when (match.groupValues[2]) {
      "s" -> Duration.ofSeconds(amount)
      "m" -> Duration.ofMinutes(amount)
      "h" -> Duration.ofHours(amount)
      "d" -> Duration.ofDays(amount)
      else -> Duration.ofDays(amount * 7)
    }.takeIf { !it.isZero }
  }
}
