package dev.restudio.data.grafana

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.time.Instant

/** One instance of an alert rule: the labels of one series, its state, since when, the value, and the error of the query. */
data class AlertInstance(val labels: Map<String, String>, val state: String, val activeAt: Instant?, val value: String?, val error: String? = null)

/**
 * An alert rule. [state] is firing, pending, normal (inactive) or recovering; [health] is ok, error or nodata. [source] is
 * "Grafana" for a rule of Grafana, or the name of the data source for a rule of Prometheus or Mimir.
 */
data class AlertRule(
  val name: String,
  val folder: String,
  val group: String,
  val source: String,
  val state: String,
  val health: String,
  val lastEvaluation: Instant?,
  val query: String,
  val labels: Map<String, String>,
  val annotations: Map<String, String>,
  val instances: List<AlertInstance>,
  val error: String?,
)

/**
 * A change of the state of an alert instance, from the state history of Grafana: the states before and after, such as
 * "Normal" and "Error", the error of the query when the evaluation failed, and the values of the queries.
 */
data class AlertEvent(
  val time: Instant,
  val rule: String,
  val previous: String,
  val state: String,
  val text: String,
  val error: String? = null,
  val values: Map<String, Double> = emptyMap(),
)

data class AlertSilence(val id: String, val state: String, val matchers: String, val createdBy: String, val comment: String, val startsAt: Instant?, val endsAt: Instant?)

/** An annotation: a mark on the time axis, such as a deploy, with its tags and dashboard. */
data class GrafanaAnnotation(val time: Instant, val end: Instant?, val text: String, val tags: List<String>, val dashboardUid: String?, val panelId: Int?, val alert: String?)

/** The alerting of a Grafana connection, and its annotations. All calls only read. */
class GrafanaAlerts(private val api: GrafanaApi) {
  /** The rules of Grafana, then the rules of the Prometheus-like data sources with a ruler. A source without rules is skipped. */
  fun rules(): List<AlertRule> {
    val own = parseRules(api.get("/api/prometheus/grafana/api/v1/rules"), "Grafana")
    val external = api.datasources().filter { it.family == GrafanaDatasource.Family.METRICS }.flatMap { source ->
      runCatching { parseRules(api.get("/api/prometheus/${GrafanaApi.encode(source.uid)}/api/v1/rules"), source.name) }.getOrDefault(emptyList())
    }
    return own + external
  }

  /**
   * The state changes of the alert instances from [from] to [to], newest first, of the rule [rule] when it is given.
   * Grafana keeps them as annotations, or in Loki. The annotations come first; the state history API of a rule adds the
   * changes that only Loki has. Without a rule, that API answers only when Grafana keeps the history in Loki.
   */
  fun history(from: Instant, to: Instant, rule: String? = null, limit: Int = 500): List<AlertEvent> {
    val annotations = parseHistory(api.get("/api/annotations?type=alert&from=${from.toEpochMilli()}&to=${to.toEpochMilli()}&limit=$limit"))
      .filter { rule == null || it.rule.equals(rule, ignoreCase = true) }
    val range = "from=${from.epochSecond}&to=${to.epochSecond}&limit=$limit"
    val extra = if (rule != null) {
      ruleUids().filterKeys { it.equals(rule, ignoreCase = true) }.values.flatMap { uid ->
        runCatching { parseHistoryFrame(api.get("/api/v1/rules/history?ruleUID=${GrafanaApi.encode(uid)}&$range"), rule) }.getOrDefault(emptyList())
      }
    }
    else if (annotations.isEmpty()) runCatching { parseHistoryFrame(api.get("/api/v1/rules/history?$range"), null) }.getOrDefault(emptyList())
    else emptyList()
    // The same change can come from both sources.
    return (annotations + extra).distinctBy { Triple(it.time.toEpochMilli() / 1000, it.state, it.text) }.sortedByDescending { it.time }
  }

  /** The uid of each Grafana rule by its title, from the ruler API that a Viewer can read. */
  fun ruleUids(): Map<String, String> {
    val folders = api.get("/api/ruler/grafana/api/v1/rules") as? JsonObject ?: return emptyMap()
    return folders.entrySet().flatMap { (_, groups) ->
      (groups as? JsonArray).orEmpty().flatMap { group ->
        group.asJsonObject.getAsJsonArray("rules")?.mapNotNull { rule ->
          val alert = rule.asJsonObject.getAsJsonObject("grafana_alert") ?: return@mapNotNull null
          (text(alert, "title") ?: return@mapNotNull null) to (text(alert, "uid") ?: return@mapNotNull null)
        }.orEmpty()
      }
    }.toMap()
  }

  fun silences(): List<AlertSilence> = (api.get("/api/alertmanager/grafana/api/v2/silences") as? JsonArray)?.mapNotNull { item ->
    val obj = item as? JsonObject ?: return@mapNotNull null
    val matchers = obj.getAsJsonArray("matchers")?.joinToString(", ") { element ->
      val matcher = element.asJsonObject
      val equal = matcher.get("isEqual")?.asBoolean != false
      val regex = matcher.get("isRegex")?.asBoolean == true
      text(matcher, "name").orEmpty() + (if (regex) (if (equal) "=~" else "!~") else (if (equal) "=" else "!=")) + "\"" + text(matcher, "value").orEmpty() + "\""
    }.orEmpty()
    AlertSilence(text(obj, "id").orEmpty(), obj.getAsJsonObject("status")?.let { text(it, "state") }.orEmpty(), matchers, text(obj, "createdBy").orEmpty(),
                 text(obj, "comment").orEmpty(), text(obj, "startsAt")?.let(::instant), text(obj, "endsAt")?.let(::instant))
  }?.sortedBy { it.state != "active" }.orEmpty()

  /** The annotations from [from] to [to], of [dashboardUid] when it is given, with all [tags]. The alert annotations are not here. */
  fun annotations(from: Instant, to: Instant, dashboardUid: String? = null, tags: List<String> = emptyList(), limit: Int = 500): List<GrafanaAnnotation> {
    val filter = buildString {
      append("type=annotation&from=${from.toEpochMilli()}&to=${to.toEpochMilli()}&limit=$limit")
      dashboardUid?.let { append("&dashboardUID=").append(GrafanaApi.encode(it)) }
      tags.forEach { append("&tags=").append(GrafanaApi.encode(it)) }
    }
    return parseAnnotations(api.get("/api/annotations?$filter"))
  }

  companion object {
    private fun text(source: JsonObject, name: String): String? = source.get(name)?.takeIf { it is JsonPrimitive }?.asString

    private fun instant(text: String): Instant? = runCatching { Instant.parse(text) }.getOrNull()?.takeIf { it.epochSecond > 0 }

    private fun map(source: JsonObject?): Map<String, String> = source?.entrySet()?.associate { (key, value) -> key to (if (value is JsonPrimitive) value.asString else value.toString()) }.orEmpty()

    /** Reads the rules of the Prometheus rules API that Grafana gives for itself and for the data sources. */
    fun parseRules(answer: JsonElement, source: String): List<AlertRule> {
      val groups = (answer as? JsonObject)?.getAsJsonObject("data")?.getAsJsonArray("groups") ?: return emptyList()
      return groups.flatMap { element ->
        val group = element.asJsonObject
        group.getAsJsonArray("rules")?.mapNotNull { item ->
          val rule = item.asJsonObject
          if (text(rule, "type") == "recording") return@mapNotNull null
          AlertRule(text(rule, "name").orEmpty(), text(group, "file").orEmpty(), text(group, "name").orEmpty(), source,
                    normalize(text(rule, "state").orEmpty()), text(rule, "health").orEmpty(), text(rule, "lastEvaluation")?.let(::instant),
                    text(rule, "query").orEmpty(), map(rule.getAsJsonObject("labels")), map(rule.getAsJsonObject("annotations")),
                    rule.getAsJsonArray("alerts")?.map { alert ->
                      val obj = alert.asJsonObject
                      // Grafana puts the error of a failed query into the annotation "Error" of the instance.
                      AlertInstance(map(obj.getAsJsonObject("labels")).filterKeys { !it.startsWith("__") || it == "__name__" },
                                    normalize(text(obj, "state").orEmpty()), text(obj, "activeAt")?.let(::instant), text(obj, "value")?.takeIf { it.isNotEmpty() },
                                    obj.getAsJsonObject("annotations")?.let { text(it, "Error") }?.takeIf { it.isNotEmpty() })
                    }.orEmpty(),
                    text(rule, "lastError")?.takeIf { it.isNotEmpty() })
        }.orEmpty()
      }
    }

    /** One name for each state: Grafana writes "Alerting" where Prometheus writes "firing". */
    fun normalize(state: String): String = when (state.lowercase()) {
      "alerting", "firing" -> "firing"
      "inactive", "normal", "ok" -> "normal"
      "nodata" -> "nodata"
      "error" -> "error"
      else -> state.lowercase()
    }

    /** The alert annotations of Grafana: the states, the error of the query and the values in "data". */
    fun parseHistory(answer: JsonElement): List<AlertEvent> = (answer as? JsonArray).orEmpty().mapNotNull { item ->
      val obj = item as? JsonObject ?: return@mapNotNull null
      val time = obj.get("time")?.asLong?.let(Instant::ofEpochMilli) ?: return@mapNotNull null
      val data = obj.getAsJsonObject("data")
      AlertEvent(time, text(obj, "alertName").orEmpty(), text(obj, "prevState").orEmpty(), text(obj, "newState").orEmpty(), text(obj, "text").orEmpty(),
                 data?.let { text(it, "error") }?.takeIf { it.isNotEmpty() }, values(data?.getAsJsonObject("values")))
    }

    /**
     * The data frame of the state history API: the columns time, text, prev, next and data. The data column holds JSON
     * with the error and the values. The time can be in milliseconds or microseconds.
     */
    fun parseHistoryFrame(answer: JsonElement, rule: String?): List<AlertEvent> {
      val frame = answer as? JsonObject ?: return emptyList()
      val names = frame.getAsJsonObject("schema")?.getAsJsonArray("fields")?.map { text(it.asJsonObject, "name").orEmpty() }.orEmpty()
      val columns = frame.getAsJsonObject("data")?.getAsJsonArray("values") ?: return emptyList()
      fun column(name: String) = names.indexOf(name).takeIf { it >= 0 }?.let { columns[it].asJsonArray }
      val times = column("time") ?: return emptyList()
      val texts = column("text")
      val previous = column("prev")
      val next = column("next")
      val data = column("data")
      return (0 until times.size()).map { i ->
        val raw = times[i].asLong
        val time = if (raw > 100_000_000_000_000L) Instant.ofEpochMilli(raw / 1000) else Instant.ofEpochMilli(raw)
        val details = data?.get(i)?.takeIf { it is JsonPrimitive }?.asString?.let { runCatching { com.google.gson.JsonParser.parseString(it).asJsonObject }.getOrNull() }
        val text = texts?.get(i)?.asString.orEmpty()
        AlertEvent(time, rule ?: text.substringBefore(" {"), previous?.get(i)?.asString.orEmpty(), next?.get(i)?.asString.orEmpty(), text,
                   details?.let { text(it, "error") }?.takeIf { it.isNotEmpty() }, values(details?.getAsJsonObject("values")))
      }
    }

    private fun values(source: JsonObject?): Map<String, Double> =
      source?.entrySet()?.mapNotNull { (key, value) -> (value as? JsonPrimitive)?.takeIf { it.isNumber }?.let { key to it.asDouble } }?.toMap().orEmpty()

    private fun JsonArray?.orEmpty(): List<JsonElement> = this?.toList().orEmpty()

    fun parseAnnotations(answer: JsonElement): List<GrafanaAnnotation> = (answer as? JsonArray)?.mapNotNull { item ->
      val obj = item as? JsonObject ?: return@mapNotNull null
      val time = obj.get("time")?.asLong?.let(Instant::ofEpochMilli) ?: return@mapNotNull null
      val end = obj.get("timeEnd")?.takeIf { it is JsonPrimitive }?.asLong?.takeIf { it > time.toEpochMilli() }?.let(Instant::ofEpochMilli)
      GrafanaAnnotation(time, end, text(obj, "text").orEmpty(), obj.getAsJsonArray("tags")?.map { it.asString }.orEmpty(),
                        text(obj, "dashboardUID")?.takeIf { it.isNotEmpty() }, obj.get("panelId")?.takeIf { it is JsonPrimitive }?.asInt,
                        text(obj, "alertName")?.takeIf { it.isNotEmpty() })
    }?.sortedByDescending { it.time }.orEmpty()
  }
}
