package dev.restudio.data.grafana

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataAdapter
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.elastic.ElasticAdapter
import dev.restudio.data.elastic.ElasticClient
import dev.restudio.data.elastic.ElasticTransport
import dev.restudio.data.logs.LogSession
import dev.restudio.data.logs.ui.LogViewEditor
import dev.restudio.data.model.ConnectionConfig
import java.net.URLEncoder
import java.time.Duration
import java.time.Instant

/**
 * Connects to the HTTP API of Grafana 9 or later. The host field takes a host name or the URL of Grafana. Without a
 * user, the password field is the token of a service account. The data sources answer through the data source proxy
 * of Grafana, so the IDE needs no address or password of Prometheus, VictoriaMetrics or Loki.
 */
class GrafanaAdapter : DataAdapter {
  override fun connect(config: ConnectionConfig, password: String?): DataSession {
    val auth = when {
      config.user.isNotEmpty() -> ElasticAdapter.authorization(config.user, password)
      !password.isNullOrEmpty() -> "Bearer $password"
      else -> null
    }
    val bases = ElasticAdapter.bases(config).map { it.removeSuffix("/api") }
    val client = ElasticClient(bases, auth, config.tlsMode, config.tlsCaFile)
    val health = client.request("GET", "/api/health", null) as? JsonObject
    // The health check needs no login, so a wrong token shows only on the first real call.
    val grafana = GrafanaApi(client)
    grafana.datasources()
    return GrafanaSession(grafana, health?.get("version")?.takeIf { it is JsonPrimitive }?.asString.orEmpty())
  }
}

/** A data source of Grafana. [family] says what the IDE can do with it. */
data class GrafanaDatasource(val uid: String, val name: String, val type: String, val isDefault: Boolean = false) {
  val family: Family
    get() = when (type) {
      in METRIC_TYPES -> Family.METRICS
      in LOG_TYPES -> Family.LOGS
      else -> Family.OTHER
    }

  enum class Family { METRICS, LOGS, OTHER }

  companion object {
    /** The types that answer the Prometheus HTTP API: Prometheus, VictoriaMetrics, Mimir, Cortex and Thanos use "prometheus". */
    val METRIC_TYPES = setOf("prometheus", "victoriametrics-datasource", "victoriametrics-metrics-datasource", "grafana-amazonprometheus-datasource")
    val LOG_TYPES = setOf("loki")
  }
}

/** One point of a metric series. The value can be NaN or infinite. */
data class MetricPoint(val time: Instant, val value: Double)

/** One time series of a query: its labels and its points. A result of an instant query has one point. */
data class MetricSeries(val labels: Map<String, String>, val points: List<MetricPoint>) {
  /** The metric name and the labels, in the PromQL form: `up{job="api"}`. */
  val title: String
    get() {
      val name = labels["__name__"].orEmpty()
      val rest = labels.filterKeys { it != "__name__" }.entries.joinToString(", ") { (key, value) -> "$key=\"$value\"" }
      return when {
        rest.isEmpty() -> name.ifEmpty { "{}" }
        else -> "$name{$rest}"
      }
    }

  companion object {
    /**
     * The short names of [series], as the legend of Grafana: only the labels whose values differ between the series. A
     * single series, or series that differ in nothing, keep the whole [title].
     */
    fun legends(series: List<MetricSeries>): List<String> {
      if (series.size < 2) return series.map { it.title }
      val keys = series.flatMap { it.labels.keys }.toSortedSet()
      val differing = keys.filter { key -> series.map { it.labels[key] }.distinct().size > 1 }
      if (differing.isEmpty()) return series.map { it.title }
      return series.map { item ->
        differing.joinToString(", ") { key -> if (key == "__name__") item.labels[key].orEmpty() else "$key=\"${item.labels[key].orEmpty()}\"" }
      }
    }
  }

  private val finite: List<Double> get() = points.map { it.value }.filter { it.isFinite() }
  val min: Double? get() = finite.minOrNull()
  val max: Double? get() = finite.maxOrNull()
  val average: Double? get() = finite.takeIf { it.isNotEmpty() }?.average()
  val last: Double? get() = points.lastOrNull()?.value

  /**
   * The parts of the range without points: a time between two points longer than twice the step, and the start or
   * the end of the range without points. A gap shows that the metric stopped, for example during an alarm.
   */
  fun gaps(from: Instant, to: Instant, step: Duration): List<Pair<Instant, Instant>> {
    val limit = step.multipliedBy(2)
    val result = mutableListOf<Pair<Instant, Instant>>()
    if (points.isEmpty()) return listOf(from to to)
    if (Duration.between(from, points.first().time) > limit) result += from to points.first().time
    points.zipWithNext().forEach { (a, b) -> if (Duration.between(a.time, b.time) > limit) result += a.time to b.time }
    if (Duration.between(points.last().time, to) > limit) result += points.last().time to to
    return result
  }
}

/** The answer of a metric query. [type] is the result type of Prometheus: matrix, vector, scalar or string. */
data class MetricResult(val type: String, val series: List<MetricSeries>, val warnings: List<String> = emptyList())

/** The calls to the HTTP API of Grafana and to its data source proxy. All calls block; do not call them on the EDT. */
class GrafanaApi(internal val client: ElasticTransport) {
  /**
   * The data sources. A Viewer cannot read `/api/datasources` in newer Grafana versions, but every user can read the
   * front end settings, which also list them.
   */
  fun datasources(): List<GrafanaDatasource> {
    val list = runCatching { client.request("GET", "/api/datasources", null) }.getOrNull() as? JsonArray
    val sources = list?.mapNotNull { element ->
      val source = element as? JsonObject ?: return@mapNotNull null
      GrafanaDatasource(text(source, "uid") ?: return@mapNotNull null, text(source, "name").orEmpty(), text(source, "type").orEmpty(),
                        source.get("isDefault")?.takeIf { it is JsonPrimitive }?.asBoolean == true)
    } ?: fromSettings(client.request("GET", "/api/frontend/settings", null))
    return sources.sortedWith(compareBy({ it.family.ordinal }, { it.name.lowercase() }))
  }

  fun datasource(idOrName: String): GrafanaDatasource {
    val all = datasources()
    return all.firstOrNull { it.uid == idOrName } ?: all.firstOrNull { it.name.equals(idOrName, ignoreCase = true) }
           ?: throw IllegalArgumentException(DataBundle.message("grafana.error.datasource", idOrName, all.joinToString { it.name }))
  }

  /** A query over a time range, with one point every [step]. */
  fun rangeQuery(source: GrafanaDatasource, expression: String, from: Instant, to: Instant, step: Duration): MetricResult {
    val query = "query=${encode(expression)}&start=${from.epochSecond}&end=${to.epochSecond}&step=${step.seconds.coerceAtLeast(1)}"
    return parse(prometheus(source, "/api/v1/query_range?$query"))
  }

  /** A query at one time, the last value of each series. */
  fun instantQuery(source: GrafanaDatasource, expression: String, time: Instant): MetricResult =
    parse(prometheus(source, "/api/v1/query?query=${encode(expression)}&time=${time.epochSecond}"))

  /**
   * A metric query of a Prometheus-like source or of Loki, over the range or at [to] when [instant] is true. A log query
   * of Loki gives log lines, not series, so it throws.
   */
  fun query(source: GrafanaDatasource, expression: String, from: Instant, to: Instant, step: Duration, instant: Boolean): MetricResult = when (source.family) {
    GrafanaDatasource.Family.METRICS -> if (instant) instantQuery(source, expression, to) else rangeQuery(source, expression, from, to, step)
    GrafanaDatasource.Family.LOGS -> {
      val path = if (instant) "/loki/api/v1/query?query=${encode(expression)}&time=${GrafanaLoki.nanos(to)}"
                 else "/loki/api/v1/query_range?query=${encode(expression)}&start=${GrafanaLoki.nanos(from)}&end=${GrafanaLoki.nanos(to)}&step=${step.seconds}"
      val answer = loki(source, path)
      if (answer.asJsonObject.getAsJsonObject("data")?.get("resultType")?.asString == "streams") {
        throw IllegalArgumentException(DataBundle.message("grafana.error.log.query", source.name))
      }
      parse(answer)
    }
    GrafanaDatasource.Family.OTHER -> throw IllegalArgumentException(DataBundle.message("grafana.error.not.metrics", source.name, source.type))
  }

  /** The metric names that contain [contains], or all names. */
  fun metricNames(source: GrafanaDatasource, contains: String?): List<String> {
    val names = values(prometheus(source, "/api/v1/label/__name__/values"))
    return if (contains.isNullOrBlank()) names else names.filter { it.contains(contains, ignoreCase = true) }
  }

  /** The values of [label], only of the series that match [match] when it is given, for example `up` or `{job="api"}`. */
  fun labelValues(source: GrafanaDatasource, label: String, match: String?): List<String> {
    val filter = match?.takeIf { it.isNotBlank() }?.let { "?match[]=${encode(it)}" }.orEmpty()
    return values(prometheus(source, "/api/v1/label/${encode(label)}/values$filter"))
  }

  /** A call to the Prometheus HTTP API of a data source through the proxy of Grafana. */
  private fun prometheus(source: GrafanaDatasource, path: String): JsonElement {
    if (source.family != GrafanaDatasource.Family.METRICS) {
      throw IllegalArgumentException(DataBundle.message("grafana.error.not.metrics", source.name, source.type))
    }
    return client.request("GET", proxy(source) + path, null)
  }

  /** A GET call to the HTTP API of Grafana. */
  fun get(path: String): JsonElement = client.request("GET", path, null)

  /** A call to the Loki HTTP API of a data source. */
  fun loki(source: GrafanaDatasource, path: String): JsonElement = client.request("GET", proxy(source) + path, null)

  private fun proxy(source: GrafanaDatasource) = "/api/datasources/proxy/uid/${encode(source.uid)}"

  fun cancel() = client.cancel()

  companion object {
    fun encode(text: String): String = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

    private fun text(source: JsonObject, name: String): String? = source.get(name)?.takeIf { it is JsonPrimitive }?.asString

    /** The data sources of `/api/frontend/settings`: an object from the name to the settings. */
    fun fromSettings(settings: JsonElement): List<GrafanaDatasource> {
      val sources = (settings as? JsonObject)?.getAsJsonObject("datasources") ?: return emptyList()
      return sources.entrySet().mapNotNull { (name, value) ->
        val source = value as? JsonObject ?: return@mapNotNull null
        val type = text(source, "type") ?: return@mapNotNull null
        // The front end settings also hold the built-in sources, such as "-- Grafana --" and "-- Mixed --".
        if (type == "grafana" || type == "datasource" || type == "mixed" || type == "dashboard") return@mapNotNull null
        GrafanaDatasource(text(source, "uid") ?: return@mapNotNull null, text(source, "name") ?: name, type,
                          source.get("isDefault")?.takeIf { it is JsonPrimitive }?.asBoolean == true)
      }
    }

    /** Reads the `data` of a Prometheus answer: a matrix, a vector, a scalar or a string. */
    fun parse(answer: JsonElement): MetricResult {
      val root = answer.asJsonObject
      if (text(root, "status") == "error") throw IllegalStateException(text(root, "error") ?: root.toString())
      val data = root.getAsJsonObject("data")
      val type = text(data, "resultType").orEmpty()
      val warnings = root.getAsJsonArray("warnings")?.map { it.asString }.orEmpty()
      val series = when (type) {
        "matrix" -> data.getAsJsonArray("result").map { item ->
          val obj = item.asJsonObject
          MetricSeries(labels(obj), obj.getAsJsonArray("values")?.map(::point).orEmpty())
        }
        "vector" -> data.getAsJsonArray("result").map { item ->
          val obj = item.asJsonObject
          MetricSeries(labels(obj), listOfNotNull(obj.get("value")?.let(::point)))
        }
        "scalar", "string" -> listOf(MetricSeries(emptyMap(), listOf(point(data.get("result")))))
        else -> emptyList()
      }
      return MetricResult(type, series, warnings)
    }

    private fun labels(item: JsonObject): Map<String, String> =
      item.getAsJsonObject("metric")?.entrySet()?.associate { (key, value) -> key to value.asString }.orEmpty()

    private fun point(pair: JsonElement): MetricPoint {
      val array = pair.asJsonArray
      val seconds = array[0].asDouble
      val value = when (val text = array[1].asString) {
        "NaN" -> Double.NaN
        "+Inf", "Inf" -> Double.POSITIVE_INFINITY
        "-Inf" -> Double.NEGATIVE_INFINITY
        else -> text.toDoubleOrNull() ?: Double.NaN
      }
      return MetricPoint(Instant.ofEpochMilli((seconds * 1000).toLong()), value)
    }

    private fun values(answer: JsonElement): List<String> =
      answer.asJsonObject.getAsJsonArray("data")?.map { it.asString }?.sorted().orEmpty()

    /** A step that gives about [points] points in the range, at least 1 second, in whole seconds. */
    fun autoStep(from: Instant, to: Instant, points: Int = 300): Duration {
      val seconds = Duration.between(from, to).seconds / points.coerceAtLeast(1)
      val nice = listOf(1L, 5, 10, 15, 30, 60, 120, 300, 600, 900, 1800, 3600, 7200, 21600, 43200, 86400)
      return Duration.ofSeconds(nice.firstOrNull { it >= seconds } ?: seconds.coerceAtLeast(1))
    }
  }
}

/**
 * The tree of a Grafana connection: the data sources, the dashboards in their folders, and the alerts. A metric
 * source opens in the metric view, a Loki source in the log view, a dashboard in the dashboard view. Grafana has no
 * console of its own.
 */
class GrafanaSession(val api: GrafanaApi, val version: String) : DataSession, LogSession {
  override val logs: GrafanaLoki = GrafanaLoki(api)
  val dashboards = GrafanaDashboards(api)
  val alerts = GrafanaAlerts(api)
  override val consoleExtension: String = "txt"

  override fun children(parent: DataNode?): List<DataNode> = when {
    parent == null -> listOf(
      DataNode(NodeKind.FOLDER, DataBundle.message("grafana.node.datasources"), mapOf(GROUP to DATASOURCES)),
      DataNode(NodeKind.FOLDER, DataBundle.message("grafana.node.dashboards"), mapOf(GROUP to DASHBOARDS)),
      DataNode(NodeKind.VIEW, DataBundle.message("grafana.node.alerts"), mapOf(ALERTS to "all"), firing(), leaf = true),
    )
    parent.path[GROUP] == DATASOURCES -> api.datasources().map { source ->
      val detail = source.type + if (source.isDefault) " · " + DataBundle.message("grafana.datasource.default") else ""
      when (source.family) {
        GrafanaDatasource.Family.LOGS -> DataNode(NodeKind.VIEW, source.name, mapOf(LogViewEditor.STREAM to source.uid, DATASOURCE to source.uid), detail, leaf = true)
        // A view node, so that a double-click opens it.
        else -> DataNode(NodeKind.VIEW, source.name, mapOf(DATASOURCE to source.uid), detail, leaf = true)
      }
    }
    parent.path[GROUP] == DASHBOARDS -> folder(null)
    parent.path.containsKey(FOLDER) -> folder(parent.path.getValue(FOLDER))
    else -> emptyList()
  }

  /** The folders and the dashboards below the folder [uid], or at the top. */
  private fun folder(uid: String?): List<DataNode> {
    val folders = dashboards.folders().filter { it.parentUid.orEmpty() == uid.orEmpty() }
      .map { DataNode(NodeKind.FOLDER, it.title, mapOf(FOLDER to it.uid)) }
    val boards = dashboards.list().filter { it.folderUid.orEmpty() == uid.orEmpty() }
      .map { DataNode(NodeKind.VIEW, it.title, mapOf(DASHBOARD to it.uid), it.tags.joinToString(", ").ifEmpty { null }, leaf = true) }
    return folders + boards
  }

  /** The number of firing alerts as the detail of the alerts node, or nothing. */
  private fun firing(): String? = runCatching {
    alerts.rules().sumOf { rule -> rule.instances.count { it.state == "firing" } }.takeIf { it > 0 }?.let { DataBundle.message("grafana.alerts.firing", it) }
  }.getOrNull()

  override fun execute(text: String): QueryResult = throw UnsupportedOperationException(DataBundle.message("grafana.error.console"))

  override fun previewQuery(node: DataNode): String? = null

  override fun cancel() = api.cancel()

  override fun close() = Unit

  companion object {
    const val DATASOURCE = "grafanaDatasource"
    const val DASHBOARD = "grafanaDashboard"
    const val FOLDER = "grafanaFolder"
    const val ALERTS = "grafanaAlerts"
    /** The metric query that a panel opens in the metric view. */
    const val QUERY = "grafanaQuery"
    private const val GROUP = "grafanaGroup"
    private const val DATASOURCES = "datasources"
    private const val DASHBOARDS = "dashboards"
  }
}
