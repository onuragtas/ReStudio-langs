package dev.restudio.data.logs

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import dev.restudio.data.elastic.ElasticTransport
import java.net.URLEncoder
import java.time.Instant

/**
 * The log records of Elasticsearch or OpenSearch, directly or through Kibana. A stream is an index pattern, for example
 * `logs-*`. The search sorts by the time field and pages with `search_after`.
 */
open class ElasticLogs(protected val client: ElasticTransport, private val indices: () -> List<Pair<String, String>>) : LogSource {
  override val languages: List<QueryLanguage> = listOf(QueryLanguage.KQL, QueryLanguage.LUCENE)

  /**
   * The data streams, and the index patterns of the indices with a date or a number at the end (`app-2026.12.18` gives
   * `app-*`). An index without such an end is its own stream. Hidden indices are left out.
   */
  override fun streams(): List<LogStream> {
    val dataStreams = runCatching {
      client.request("GET", "/_data_stream", null).asJsonObject.getAsJsonArray("data_streams")
        .map { it.asJsonObject }
        .filter { it.get("hidden")?.asBoolean != true && !it.get("name").asString.startsWith(".") }
        .map { stream ->
          val name = stream.get("name").asString
          val time = stream.getAsJsonObject("timestamp_field")?.get("name")?.asString ?: LogStream.DEFAULT_TIME_FIELD
          LogStream(name, name, LogStream.Kind.INDEX, name, time)
        }
    }.getOrDefault(emptyList())
    val names = indices().map { it.first }.filterNot { it.startsWith(".") }
    val patterns = names.groupBy(::patternOf).map { (pattern, members) ->
      val value = if (members.size == 1 && pattern == members[0]) members[0] else pattern
      LogStream(value, value, LogStream.Kind.INDEX, value)
    }
    return (dataStreams + patterns).distinctBy { it.id }.sortedBy { it.title }
  }

  private val fieldCache = java.util.concurrent.ConcurrentHashMap<String, Map<String, LogField>>()

  /**
   * The field that an aggregation can use for [field]. A text field cannot aggregate, so its keyword sub-field takes its
   * place, as in Kibana. An unknown field stays as it is, and the server gives the error.
   */
  fun aggregationField(stream: LogStream, field: String): String {
    val known = fieldCache[stream.pattern] ?: runCatching { fields(stream).associateBy { it.name } }.getOrDefault(emptyMap())
    if (known[field]?.aggregatable != false) return field
    return listOf("$field.keyword", "$field.raw").firstOrNull { known[it]?.aggregatable == true } ?: field
  }

  override fun fields(stream: LogStream): List<LogField> {
    val caps = client.request("GET", "/${encodePath(stream.pattern)}/_field_caps?fields=*&ignore_unavailable=true&allow_no_indices=true", null)
      .asJsonObject.getAsJsonObject("fields") ?: return emptyList()
    return caps.entrySet().filterNot { it.key.startsWith("_") }.mapNotNull { (name, types) ->
      val all = types.asJsonObject.entrySet().filter { it.key != "unmapped" }
      val (type, info) = all.firstOrNull() ?: return@mapNotNull null
      if (type == "object" || type == "nested") return@mapNotNull null
      LogField(name, type, all.all { it.value.asJsonObject.get("aggregatable")?.asBoolean == true } && info.asJsonObject.get("aggregatable")?.asBoolean == true)
    }.sortedBy { it.name }.also { list -> fieldCache[stream.pattern] = list.associateBy { it.name } }
  }

  override fun search(query: LogQuery): LogPage {
    val start = System.nanoTime()
    val order = if (query.ascending) "asc" else "desc"
    val body = JsonObject().apply {
      addProperty("size", query.size)
      addProperty("track_total_hits", true)
      add("query", query(query))
      add("sort", JsonArray().apply {
        if (query.stream.timeField.isNotEmpty()) {
          add(JsonObject().apply { add(query.stream.timeField, JsonObject().apply { addProperty("order", order); addProperty("unmapped_type", "date") }) })
        }
        add(JsonObject().apply { add("_doc", JsonObject().apply { addProperty("order", order) }) })
      })
      query.after?.sortValues?.takeIf { it.isNotEmpty() }?.let { values -> add("search_after", JsonArray().apply { values.forEach(::add) }) }
      if (query.fields.isNotEmpty()) add("_source", JsonArray().apply { query.fields.forEach(::add) })
    }
    val response = client.request("POST", "/${encodePath(query.stream.pattern)}/_search?ignore_unavailable=true&allow_no_indices=true", body.toString()).asJsonObject
    val hits = response.getAsJsonObject("hits")
    val records = hits.getAsJsonArray("hits").map { record(it.asJsonObject, query.stream.timeField) }
    val total = hits.get("total")?.let { if (it is JsonObject) it.get("value").asLong else it.asLong }
    val lowerBound = (hits.get("total") as? JsonObject)?.get("relation")?.asString == "gte"
    val next = records.lastOrNull()?.takeIf { records.size == query.size }?.let { LogCursor(it.sort) }
    return LogPage(records, total, next, (System.nanoTime() - start) / 1_000_000, lowerBound)
  }

  override fun histogram(query: LogQuery, buckets: Int, levelField: String?): LogHistogram {
    val (from, to) = query.resolved
    val interval = LogHistograms.interval(from, to, buckets)
    if (query.stream.timeField.isEmpty()) return LogHistogram(interval, emptyList())
    val body = JsonObject().apply {
      addProperty("size", 0)
      add("query", query(query))
      add("aggs", JsonObject().apply {
        add("time", JsonObject().apply {
          add("date_histogram", JsonObject().apply {
            addProperty("field", query.stream.timeField)
            addProperty("fixed_interval", "${interval}ms")
            addProperty("min_doc_count", 0)
            add("extended_bounds", JsonObject().apply { addProperty("min", from.toEpochMilli()); addProperty("max", to.toEpochMilli()) })
          })
          if (levelField != null) add("aggs", JsonObject().apply { add("level", terms(aggregationField(query.stream, levelField), 10)) })
        })
      })
    }
    val response = client.request("POST", "/${encodePath(query.stream.pattern)}/_search?ignore_unavailable=true&allow_no_indices=true", body.toString()).asJsonObject
    val list = response.getAsJsonObject("aggregations")?.getAsJsonObject("time")?.getAsJsonArray("buckets") ?: JsonArray()
    return LogHistogram(interval, list.map { element ->
      val bucket = element.asJsonObject
      val levels = bucket.getAsJsonObject("level")?.getAsJsonArray("buckets")?.associate { it.asJsonObject.get("key").asString to it.asJsonObject.get("doc_count").asLong }.orEmpty()
      LogHistogram.Bucket(Instant.ofEpochMilli(bucket.get("key").asLong), bucket.get("doc_count").asLong, levels)
    })
  }

  override fun values(query: LogQuery, field: String, size: Int): FieldValues {
    val body = JsonObject().apply {
      addProperty("size", 0)
      addProperty("track_total_hits", true)
      add("query", query(query))
      add("aggs", JsonObject().apply { add("values", terms(aggregationField(query.stream, field), size)) })
    }
    val response = client.request("POST", "/${encodePath(query.stream.pattern)}/_search?ignore_unavailable=true&allow_no_indices=true", body.toString()).asJsonObject
    val total = response.getAsJsonObject("hits").get("total").let { if (it is JsonObject) it.get("value").asLong else it.asLong }
    val values = response.getAsJsonObject("aggregations").getAsJsonObject("values")
    val list = values.getAsJsonArray("buckets").map { (it.asJsonObject.get("key_as_string") ?: it.asJsonObject.get("key")).asString to it.asJsonObject.get("doc_count").asLong }
    return FieldValues(field, list, total, values.get("sum_other_doc_count")?.asLong ?: 0)
  }

  override fun cancel() = client.cancel()

  /** The query DSL of [query]: the time range, the query text and the filters. */
  fun query(query: LogQuery): JsonObject {
    val filter = JsonArray()
    val mustNot = JsonArray()
    if (query.stream.timeField.isNotEmpty()) {
      val (from, to) = query.resolved
      filter.add(JsonObject().apply {
        add("range", JsonObject().apply {
          add(query.stream.timeField, JsonObject().apply {
            addProperty("gte", from.toString())
            addProperty("lte", to.toString())
            addProperty("format", "strict_date_optional_time")
          })
        })
      })
    }
    if (query.text.isNotBlank()) filter.add(textQuery(query.text, query.language))
    for (item in query.filters.filter { it.enabled }) {
      val condition = if (item.value == null) JsonObject().apply { add("exists", JsonObject().apply { addProperty("field", item.field) }) }
                      else JsonObject().apply { add("match_phrase", JsonObject().apply { addProperty(item.field, item.value) }) }
      (if (item.negate) mustNot else filter).add(condition)
    }
    return JsonObject().apply { add("bool", JsonObject().apply { add("filter", filter); if (mustNot.size() > 0) add("must_not", mustNot) }) }
  }

  private fun terms(field: String, size: Int) = JsonObject().apply { add("terms", JsonObject().apply { addProperty("field", field); addProperty("size", size) }) }

  companion object {
    fun textQuery(text: String, language: QueryLanguage): JsonObject = when (language) {
      QueryLanguage.KQL -> Kql.toDsl(text)
      else -> JsonObject().apply {
        add("query_string", JsonObject().apply {
          addProperty("query", text)
          addProperty("analyze_wildcard", true)
        })
      }
    }

    fun record(hit: JsonObject, timeField: String): LogRecord {
      val source = hit.getAsJsonObject("_source") ?: JsonObject()
      val fields = LogRecord.flatten(source)
      val sort = hit.getAsJsonArray("sort")?.toList().orEmpty()
      val time = sort.firstOrNull()?.takeIf { timeField.isNotEmpty() && it is JsonPrimitive && it.isNumber }?.let { Instant.ofEpochMilli(it.asLong) }
                 ?: fields[timeField]?.takeIf { it is JsonPrimitive }?.let { parseTime(it.asString) }
      return LogRecord(hit.get("_id")?.asString.orEmpty(), hit.get("_index")?.asString.orEmpty(), time, fields, sort)
    }

    fun parseTime(text: String): Instant? = runCatching { Instant.parse(text) }.getOrNull()
                                             ?: runCatching { java.time.OffsetDateTime.parse(text).toInstant() }.getOrNull()
                                             ?: text.toLongOrNull()?.let(Instant::ofEpochMilli)

    /** The index pattern of an index name: a date or a number at the end becomes `*`. */
    fun patternOf(index: String): String {
      val match = Regex("""^(.+?[-_.])(\d{4}[-_.]?\d{2}([-_.]?\d{2})?([-_.].*)?|\d{4,}|\d{6}-\d+)$""").find(index) ?: return index
      return match.groupValues[1] + "*"
    }

    private fun encodePath(pattern: String) = pattern.split(',').joinToString(",") { URLEncoder.encode(it.trim(), Charsets.UTF_8).replace("%2A", "*").replace("+", "%20") }
  }
}

/** The intervals of the histogram. */
object LogHistograms {
  private val NICE = listOf(
    1_000L, 5_000L, 10_000L, 30_000L, 60_000L, 5 * 60_000L, 10 * 60_000L, 30 * 60_000L, 3_600_000L, 3 * 3_600_000L, 6 * 3_600_000L,
    12 * 3_600_000L, 86_400_000L, 7 * 86_400_000L, 30 * 86_400_000L,
  )

  /** The interval in milliseconds that gives about [buckets] bars between [from] and [to]. */
  fun interval(from: Instant, to: Instant, buckets: Int): Long {
    val span = (to.toEpochMilli() - from.toEpochMilli()).coerceAtLeast(1)
    val raw = span / buckets.coerceAtLeast(1)
    return NICE.firstOrNull { it >= raw } ?: NICE.last()
  }

  /** The Graylog time unit of [millis], for example `5m`. */
  fun graylogUnit(millis: Long): String = when {
    millis % 86_400_000L == 0L -> "${millis / 86_400_000L}d"
    millis % 3_600_000L == 0L -> "${millis / 3_600_000L}h"
    millis % 60_000L == 0L -> "${millis / 60_000L}m"
    else -> "${(millis / 1000).coerceAtLeast(1)}s"
  }
}
