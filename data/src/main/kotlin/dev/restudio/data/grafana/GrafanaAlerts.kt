package dev.restudio.data.grafana

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.time.Instant

/** One instance of an alert rule: the labels of one series, its state, since when, and the value. */
data class AlertInstance(val labels: Map<String, String>, val state: String, val activeAt: Instant?, val value: String?)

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

/** A change of the state of an alert instance, from the state history of Grafana. */
data class AlertEvent(val time: Instant, val rule: String, val previous: String, val state: String, val text: String)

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

  /** The state changes of the alert instances from [from] to [to], newest first. They come from the annotations of Grafana. */
  fun history(from: Instant, to: Instant, limit: Int = 500): List<AlertEvent> =
    (api.get("/api/annotations?type=alert&from=${from.toEpochMilli()}&to=${to.toEpochMilli()}&limit=$limit") as? JsonArray)?.mapNotNull { item ->
      val obj = item as? JsonObject ?: return@mapNotNull null
      val time = obj.get("time")?.asLong?.let(Instant::ofEpochMilli) ?: return@mapNotNull null
      AlertEvent(time, text(obj, "alertName").orEmpty(), text(obj, "prevState").orEmpty(), text(obj, "newState").orEmpty(), text(obj, "text").orEmpty())
    }?.sortedByDescending { it.time }.orEmpty()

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
                      AlertInstance(map(obj.getAsJsonObject("labels")).filterKeys { !it.startsWith("__") || it == "__name__" },
                                    normalize(text(obj, "state").orEmpty()), text(obj, "activeAt")?.let(::instant), text(obj, "value"))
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
