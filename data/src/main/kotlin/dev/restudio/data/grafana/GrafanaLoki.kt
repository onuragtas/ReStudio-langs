package dev.restudio.data.grafana

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import dev.restudio.data.logs.FieldValues
import dev.restudio.data.logs.LogCursor
import dev.restudio.data.logs.LogField
import dev.restudio.data.logs.LogFilter
import dev.restudio.data.logs.LogHistogram
import dev.restudio.data.logs.LogPage
import dev.restudio.data.logs.LogQuery
import dev.restudio.data.logs.LogRecord
import dev.restudio.data.logs.LogSource
import dev.restudio.data.logs.LogStream
import dev.restudio.data.logs.QueryLanguage
import java.time.Duration
import java.time.Instant

/**
 * The log records of the Loki data sources of a Grafana connection. Each Loki data source is one stream. The query is
 * LogQL. A text without a stream selector is a line filter, and the source adds a selector that matches all streams.
 */
class GrafanaLoki(private val api: GrafanaApi) : LogSource {
  override val languages: List<QueryLanguage> = listOf(QueryLanguage.LOGQL)

  /** The labels of each data source, for the filters. Loki gives them for a time range, so they come once. */
  private val labelCache = HashMap<String, List<String>>()

  override fun streams(): List<LogStream> = api.datasources().filter { it.family == GrafanaDatasource.Family.LOGS }
    .map { LogStream(it.uid, it.name, LogStream.Kind.STREAM, timeField = TIME) }

  override fun fields(stream: LogStream): List<LogField> =
    (listOf(LogField(TIME, "date", false), LogField(LINE, "text", false)) + labels(stream).map { LogField(it, "keyword") })

  private fun labels(stream: LogStream): List<String> = labelCache.getOrPut(stream.id) {
    val now = Instant.now()
    val answer = api.loki(source(stream), "/loki/api/v1/labels?start=${nanos(now.minus(Duration.ofHours(6)))}&end=${nanos(now)}")
    answer.asJsonObject.getAsJsonArray("data")?.map { it.asString }?.filterNot { it.startsWith("__") }?.sorted().orEmpty()
  }

  override fun search(query: LogQuery): LogPage {
    val started = System.nanoTime()
    val (from, to) = query.resolved
    val after = query.after?.sortValues?.firstOrNull()?.asString?.toLongOrNull()
    val start = if (query.ascending && after != null) after + 1 else nanos(from)
    val end = if (!query.ascending && after != null) after else nanos(to)
    val expression = expression(query, labels(query.stream))
    val direction = if (query.ascending) "forward" else "backward"
    val answer = api.loki(source(query.stream), "/loki/api/v1/query_range?query=${GrafanaApi.encode(expression)}" +
                                                "&start=$start&end=$end&limit=${query.size}&direction=$direction")
    val records = records(answer).let { if (query.ascending) it.sortedBy { r -> r.sort[0].asLong } else it.sortedByDescending { r -> r.sort[0].asLong } }
      .take(query.size)
    val total = runCatching { count(query, expression) }.getOrNull()
    val next = records.lastOrNull()?.takeIf { records.size == query.size }?.let { LogCursor(listOf(it.sort[0])) }
    return LogPage(records, total, next, (System.nanoTime() - started) / 1_000_000)
  }

  /** The number of records in the range, from `count_over_time`. */
  private fun count(query: LogQuery, expression: String): Long {
    val (from, to) = query.resolved
    val seconds = Duration.between(from, to).seconds.coerceAtLeast(1)
    val answer = api.loki(source(query.stream), "/loki/api/v1/query?query=${GrafanaApi.encode("sum(count_over_time($expression [${seconds}s]))")}&time=${nanos(to)}")
    return vector(answer).firstOrNull()?.second?.toLong() ?: 0
  }

  override fun histogram(query: LogQuery, buckets: Int, levelField: String?): LogHistogram {
    val (from, to) = query.resolved
    val step = Duration.between(from, to).dividedBy(buckets.coerceAtLeast(1).toLong()).seconds.coerceAtLeast(1)
    val labels = labels(query.stream)
    val expression = expression(query, labels)
    val split = levelField?.takeIf { it in labels }
    val metric = if (split != null) "sum by ($split) (count_over_time($expression [${step}s]))" else "sum(count_over_time($expression [${step}s]))"
    val answer = api.loki(source(query.stream), "/loki/api/v1/query_range?query=${GrafanaApi.encode(metric)}" +
                                                "&start=${nanos(from)}&end=${nanos(to)}&step=$step")
    val counts = sortedMapOf<Instant, MutableMap<String, Long>>()
    for (series in answer.asJsonObject.getAsJsonObject("data").getAsJsonArray("result")) {
      val obj = series.asJsonObject
      val level = split?.let { obj.getAsJsonObject("metric")?.get(it)?.asString }.orEmpty()
      for (value in obj.getAsJsonArray("values")) {
        val time = Instant.ofEpochSecond(value.asJsonArray[0].asDouble.toLong())
        val count = value.asJsonArray[1].asString.toDouble().toLong()
        counts.getOrPut(time) { HashMap() }.merge(level, count, Long::plus)
      }
    }
    return LogHistogram(step * 1000, counts.map { (time, levels) ->
      LogHistogram.Bucket(time, levels.values.sum(), if (split != null) levels else emptyMap())
    })
  }

  override fun values(query: LogQuery, field: String, size: Int): FieldValues {
    val (from, to) = query.resolved
    val seconds = Duration.between(from, to).seconds.coerceAtLeast(1)
    val labels = labels(query.stream)
    val base = expression(query, labels) + if (field in labels) "" else " | json"
    val metric = "topk($size, sum by ($field) (count_over_time($base [${seconds}s])))"
    val answer = api.loki(source(query.stream), "/loki/api/v1/query?query=${GrafanaApi.encode(metric)}&time=${nanos(to)}")
    val top = vector(answer, field).filter { it.first.isNotEmpty() }.sortedByDescending { it.second }.map { it.first to it.second.toLong() }
    val total = runCatching { count(query, expression(query, labels)) }.getOrDefault(top.sumOf { it.second })
    return FieldValues(field, top, total, (total - top.sumOf { it.second }).coerceAtLeast(0))
  }

  private fun source(stream: LogStream): GrafanaDatasource = api.datasource(stream.id)

  override fun cancel() = api.cancel()

  companion object {
    /** The pseudo fields of a record: the time and the log line. The labels are the other fields. */
    const val TIME = "timestamp"
    const val LINE = "line"

    private val DEFAULT_LABELS = listOf("service_name", "app", "job", "namespace", "container", "filename")

    fun nanos(time: Instant): Long = time.epochSecond * 1_000_000_000 + time.nano

    /**
     * The LogQL of [query]. A text that starts with `{` is a whole LogQL query. A text that starts with `|` is a pipeline
     * after a selector of all streams. Another text is a line filter. The filters become label filters of the pipeline;
     * a filter on a field that is no label needs the `json` parser, and a filter on the line is a line filter.
     */
    fun expression(query: LogQuery, labels: List<String>): String {
      val text = query.text.trim()
      val selector = DEFAULT_LABELS.firstOrNull { it in labels } ?: labels.firstOrNull() ?: "job"
      val all = "{$selector=~\".+\"}"
      val base = when {
        text.startsWith("{") -> text
        text.isEmpty() || text == "*" -> all
        text.startsWith("|") -> "$all $text"
        else -> "$all |= ${quote(text)}"
      }
      val filters = query.filters.filter { it.enabled }
      if (filters.isEmpty()) return base
      val parse = if (filters.any { it.field != LINE && it.field !in labels } && !base.contains("| json")) " | json" else ""
      return base + parse + filters.mapNotNull(::step).joinToString("") { " $it" }
    }

    /** One step of the pipeline for [filter]: a line filter for the line, or a label filter. */
    private fun step(filter: LogFilter): String? = when {
      filter.field == LINE -> filter.value?.let { (if (filter.negate) "!= " else "|= ") + quote(it) }
      filter.value == null -> "| ${filter.field}${if (filter.negate) "=" else "!="}\"\""
      else -> "| ${filter.field}${if (filter.negate) "!=" else "="}${quote(filter.value)}"
    }

    private fun quote(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    /** The records of a `streams` answer: the labels and the fields of a JSON line. */
    fun records(answer: JsonElement): List<LogRecord> {
      val result = answer.asJsonObject.getAsJsonObject("data").getAsJsonArray("result")
      return result.flatMap { item ->
        val obj = item.asJsonObject
        val labels = obj.getAsJsonObject("stream")?.entrySet()?.associate { (key, value) -> key to value }.orEmpty()
        obj.getAsJsonArray("values").map { pair ->
          val ns = pair.asJsonArray[0].asString
          val line = pair.asJsonArray[1].asString
          val fields = LinkedHashMap<String, JsonElement>()
          fields[LINE] = JsonPrimitive(line)
          if (line.startsWith("{")) {
            runCatching { JsonParser.parseString(line) as? JsonObject }.getOrNull()?.let { LogRecord.flatten(it, into = fields) }
          }
          labels.forEach { (key, value) -> fields.putIfAbsent(key, value) }
          val nanos = ns.toLong()
          val time = Instant.ofEpochSecond(nanos / 1_000_000_000, nanos % 1_000_000_000)
          LogRecord("$ns-${(labels.toString() + line).hashCode()}", "", time, fields, listOf(JsonPrimitive(nanos)))
        }
      }
    }

    /** The label [label] (or nothing) and the value of each series of a `vector` answer. */
    private fun vector(answer: JsonElement, label: String? = null): List<Pair<String, Double>> =
      answer.asJsonObject.getAsJsonObject("data").getAsJsonArray("result").map { item ->
        val obj = item.asJsonObject
        val name = label?.let { obj.getAsJsonObject("metric")?.get(it)?.asString }.orEmpty()
        name to obj.getAsJsonArray("value")[1].asString.toDouble()
      }
  }
}
