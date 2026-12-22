package dev.restudio.data.logs

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.time.Duration
import java.time.Instant

/**
 * A place that holds log records: a Graylog stream, a Kibana data view, a Kibana saved search, or an Elasticsearch
 * index pattern. [id] is unique in one connection.
 */
data class LogStream(
  val id: String,
  val title: String,
  val kind: Kind,
  /** The index pattern of an Elasticsearch search. Graylog does not use it. */
  val pattern: String = "",
  /** The time field. An empty field means that the stream has no time field, and the view sorts by the order of the source. */
  val timeField: String = DEFAULT_TIME_FIELD,
  /** The query of a saved search. */
  val savedQuery: String = "",
  val savedLanguage: QueryLanguage? = null,
  /** The columns of a saved search. */
  val savedColumns: List<String> = emptyList(),
) {
  enum class Kind { STREAM, DATA_VIEW, SAVED_SEARCH, INDEX }

  companion object {
    const val DEFAULT_TIME_FIELD = "@timestamp"
  }
}

/** The query languages of the log view. */
enum class QueryLanguage(val displayName: String) {
  /** The Kibana Query Language. The view translates it to the Elasticsearch query DSL. */
  KQL("KQL"),

  /** The Lucene syntax of the Elasticsearch `query_string` query. */
  LUCENE("Lucene"),

  /** The search syntax of Graylog. It is near to Lucene. */
  GRAYLOG("Graylog"),

  /** The query language of Loki. A text without a stream selector is a line filter. */
  LOGQL("LogQL");

  override fun toString() = displayName
}

/** A time range. A relative range ends now. */
sealed interface TimeRange {
  /** The start and the end at [now]. */
  fun resolve(now: Instant = Instant.now()): Pair<Instant, Instant>

  /** The last [seconds] seconds. */
  data class Relative(val seconds: Long) : TimeRange {
    override fun resolve(now: Instant) = now.minusSeconds(seconds) to now
  }

  data class Absolute(val from: Instant, val to: Instant) : TimeRange {
    override fun resolve(now: Instant) = from to to
  }

  companion object {
    val PRESETS: List<Relative> = listOf(5L * 60, 15L * 60, 30L * 60, 3600L, 4 * 3600L, 12 * 3600L, 24 * 3600L, 3 * 86400L, 7 * 86400L, 30 * 86400L)
      .map(::Relative)

    /**
     * Parses a time: an ISO instant (`2026-12-18T10:00:00Z`), a local date and time (`2026-12-18 10:00`), or a time
     * relative to now (`now`, `now-15m`, `now-2h`, `now-1d`). Gives null for another text.
     */
    fun parseTime(text: String, now: Instant = Instant.now(), zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): Instant? {
      val value = text.trim()
      if (value.equals("now", ignoreCase = true)) return now
      Regex("""now\s*-\s*(\d+)\s*([smhdw])""", RegexOption.IGNORE_CASE).matchEntire(value)?.let { match ->
        return now.minus(unit(match.groupValues[2].lowercase()).multipliedBy(match.groupValues[1].toLong()))
      }
      runCatching { return Instant.parse(value) }
      runCatching { return java.time.OffsetDateTime.parse(value).toInstant() }
      for (pattern in listOf("yyyy-MM-dd HH:mm:ss.SSS", "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd'T'HH:mm")) {
        runCatching { return java.time.LocalDateTime.parse(value, java.time.format.DateTimeFormatter.ofPattern(pattern)).atZone(zone).toInstant() }
      }
      runCatching { return java.time.LocalDate.parse(value).atStartOfDay(zone).toInstant() }
      return null
    }

    private fun unit(letter: String): Duration = when (letter) {
      "s" -> Duration.ofSeconds(1)
      "m" -> Duration.ofMinutes(1)
      "h" -> Duration.ofHours(1)
      "d" -> Duration.ofDays(1)
      else -> Duration.ofDays(7)
    }

    /** A short name of a relative range, for example `15m` or `7d`. */
    fun shortName(seconds: Long): String = when {
      seconds % 86400 == 0L -> "${seconds / 86400}d"
      seconds % 3600 == 0L -> "${seconds / 3600}h"
      seconds % 60 == 0L -> "${seconds / 60}m"
      else -> "${seconds}s"
    }
  }
}

/**
 * One condition of the filter bar. [value] is null for an "exists" filter. A disabled filter stays in the bar, but the
 * search does not use it.
 */
data class LogFilter(val field: String, val value: String?, val negate: Boolean = false, val enabled: Boolean = true)

/**
 * One search. [after] is the cursor of the previous page, or null for the first page. With [ascending], the oldest
 * records come first.
 */
data class LogQuery(
  val stream: LogStream,
  val text: String,
  val language: QueryLanguage,
  val range: TimeRange,
  val filters: List<LogFilter> = emptyList(),
  val size: Int = 200,
  val after: LogCursor? = null,
  val ascending: Boolean = false,
  /** The fields that the search must return. Empty means all fields. Graylog needs the list. */
  val fields: List<String> = emptyList(),
  /** The time range as fixed times. The view resolves a relative range once, so that the pages of one search match. */
  val resolved: Pair<Instant, Instant> = range.resolve(),
)

/** Where the next page starts. Elasticsearch gives sort values, Graylog an offset. */
data class LogCursor(val sortValues: List<JsonElement> = emptyList(), val offset: Int = 0)

/**
 * One log record. [fields] holds the flat fields: a nested object of the source is a dotted name (`kubernetes.pod.name`).
 * [id] and [index] find the record again, for example for its surrounding records.
 */
data class LogRecord(
  val id: String,
  val index: String,
  val time: Instant?,
  val fields: Map<String, JsonElement>,
  /** The sort values of Elasticsearch, for the next page and for the surrounding records. */
  val sort: List<JsonElement> = emptyList(),
) {
  /** The text of [field], or null when the record does not have it. An array is the values with commas. */
  fun text(field: String): String? = fields[field]?.let(::textOf)

  companion object {
    fun textOf(value: JsonElement): String? = when {
      value.isJsonNull -> null
      value is JsonPrimitive -> value.asString
      value.isJsonArray -> value.asJsonArray.joinToString(", ") { textOf(it) ?: "null" }
      else -> value.toString()
    }

    /** The flat fields of [source]: `{"a": {"b": 1}}` gives `a.b`. An array of objects stays one value. */
    fun flatten(source: JsonObject, prefix: String = "", into: MutableMap<String, JsonElement> = LinkedHashMap()): Map<String, JsonElement> {
      for ((key, value) in source.entrySet()) {
        val name = if (prefix.isEmpty()) key else "$prefix.$key"
        if (value is JsonObject && value.size() > 0) flatten(value, name, into) else into[name] = value
      }
      return into
    }
  }
}

/** One page of records. [total] is the number of all records of the search, or null when the source does not count. */
data class LogPage(val records: List<LogRecord>, val total: Long?, val next: LogCursor?, val millis: Long, val totalIsLowerBound: Boolean = false)

/** The number of records in each time interval, and the number of each level in it. */
data class LogHistogram(val intervalMillis: Long, val buckets: List<Bucket>) {
  data class Bucket(val start: Instant, val count: Long, val levels: Map<String, Long> = emptyMap())
}

/** The most frequent values of one field in the records of a search. [other] counts the records with another value. */
data class FieldValues(val field: String, val values: List<Pair<String, Long>>, val total: Long, val other: Long = 0)

/** A field of a stream. [aggregatable] is true when the source can count its values. */
data class LogField(val name: String, val type: String, val aggregatable: Boolean = true)

/**
 * Searches the log records of one connection. The data sessions of Graylog, Kibana and Elasticsearch give it. All calls
 * block; do not call them on the EDT.
 */
interface LogSource {
  /** The streams, data views and saved searches of the connection. */
  fun streams(): List<LogStream>

  fun fields(stream: LogStream): List<LogField>

  fun search(query: LogQuery): LogPage

  /** The number of records over time, in about [buckets] intervals. [levelField] splits each interval by the values of the field. */
  fun histogram(query: LogQuery, buckets: Int, levelField: String?): LogHistogram

  /** The [size] most frequent values of [field]. */
  fun values(query: LogQuery, field: String, size: Int): FieldValues

  /** The query languages that the source takes. The first one is the default. */
  val languages: List<QueryLanguage>

  /** The web page of the search in the user interface of the source, or null. */
  fun browserUrl(query: LogQuery): String? = null

  /** Stops the request that runs now. Another thread calls it. */
  fun cancel() = Unit
}

/** A data session that holds log records. */
interface LogSession {
  val logs: LogSource
}

/** The level fields and the trace fields that the view looks for, in this order. */
object LogFields {
  val LEVEL = listOf("level", "log.level", "severity", "loglevel", "log_level", "levelname", "level_name", "lvl")
  val MESSAGE = listOf("message", "msg", "log", "full_message", "event.original", "line")
  val TRACE = listOf("trace_id", "traceId", "trace.id", "traceID", "trace", "otelTraceID", "dd.trace_id", "x_request_id", "request_id", "requestId", "correlation_id", "correlationId")
  val CONTEXT = listOf("kubernetes.pod.name", "kubernetes.pod_name", "pod", "host.name", "hostname", "host", "source", "service.name", "service", "container.name", "container_name", "app", "application")

  /** The field names of [records], sorted. The log view uses them when the source gives no field list. */
  fun recordFields(records: List<LogRecord>): List<String> = records.flatMapTo(HashSet()) { it.fields.keys }.sorted()

  /** The first name of [candidates] that [names] contains. */
  fun first(candidates: List<String>, names: Collection<String>): String? = candidates.firstOrNull { it in names }

  /**
   * The level of a value: the names of the logging libraries and the syslog numbers (Graylog keeps the level as a
   * number). Gives null for another value.
   */
  fun level(value: String?): Level? {
    val text = value?.trim()?.lowercase() ?: return null
    return when (text) {
      "0", "1", "2", "emerg", "emergency", "alert", "crit", "critical", "fatal", "panic" -> Level.FATAL
      "3", "err", "error", "severe" -> Level.ERROR
      "4", "warn", "warning" -> Level.WARN
      "5", "6", "notice", "info", "information", "informational" -> Level.INFO
      "7", "debug", "fine", "config" -> Level.DEBUG
      "trace", "finer", "finest", "verbose" -> Level.TRACE
      else -> null
    }
  }

  /** The syslog names of the levels 0 to 7, as Graylog shows them. */
  private val SYSLOG = listOf("emerg", "alert", "crit", "error", "warn", "notice", "info", "debug")

  /** The text of a level badge: the syslog name for a syslog number, else the value itself. */
  fun levelLabel(value: String?): String {
    val text = value?.trim().orEmpty()
    return text.toIntOrNull()?.let { SYSLOG.getOrNull(it) } ?: text
  }

  enum class Level { FATAL, ERROR, WARN, INFO, DEBUG, TRACE }
}
