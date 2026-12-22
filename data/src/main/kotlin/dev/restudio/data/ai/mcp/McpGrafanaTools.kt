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
  val ALL = setOf("grafana_datasources", "grafana_metrics", "grafana_query")

  /** The tools that give only names, not values. */
  val NAME_TOOLS = setOf("grafana_datasources", "grafana_metrics")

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
      else -> throw McpToolError("Unknown tool: $name")
    }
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
    val result = when (source.family) {
      GrafanaDatasource.Family.METRICS -> if (instant) api.instantQuery(source, expression, to) else api.rangeQuery(source, expression, from, to, step)
      GrafanaDatasource.Family.LOGS -> loki(api, source, expression, from, to, step, instant)
      GrafanaDatasource.Family.OTHER -> throw McpToolError("The data source \"${source.name}\" is ${source.type}. grafana_query reads Prometheus, " +
                                                           "VictoriaMetrics, Mimir, Thanos and Loki data sources.")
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

  /** A metric query of Loki. A log query gives log lines, and search_logs is the tool for them. */
  private fun loki(api: GrafanaApi, source: GrafanaDatasource, expression: String, from: Instant, to: Instant, step: Duration, instant: Boolean): MetricResult {
    val path = if (instant) "/loki/api/v1/query?query=${GrafanaApi.encode(expression)}&time=${GrafanaLoki.nanos(to)}"
               else "/loki/api/v1/query_range?query=${GrafanaApi.encode(expression)}&start=${GrafanaLoki.nanos(from)}&end=${GrafanaLoki.nanos(to)}&step=${step.seconds}"
    val answer = api.loki(source, path)
    val type = answer.asJsonObject.getAsJsonObject("data")?.get("resultType")?.asString
    if (type == "streams") throw McpToolError("This is a log query. Use search_logs with the stream \"${source.name}\", or a metric query such as count_over_time.")
    return GrafanaApi.parse(answer)
  }

  /** The time range of [arguments]: last, or from and to. */
  fun range(arguments: JsonObject, now: Instant): Pair<Instant, Instant> {
    val fromText = McpToolProvider.text(arguments, "from")
    if (fromText != null) {
      val from = TimeRange.parseTime(fromText, now) ?: throw McpToolError("Cannot read the time \"$fromText\". Use an ISO time or now-6h.")
      val to = McpToolProvider.text(arguments, "to")?.let { TimeRange.parseTime(it, now) ?: throw McpToolError("Cannot read the time \"$it\".") } ?: now
      if (!from.isBefore(to)) throw McpToolError("from must be before to.")
      return from to to
    }
    val last = McpToolProvider.text(arguments, "last") ?: "1h"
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
