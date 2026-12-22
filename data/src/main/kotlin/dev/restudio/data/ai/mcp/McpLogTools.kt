package dev.restudio.data.ai.mcp

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import dev.restudio.data.logs.LogContext
import dev.restudio.data.logs.LogCursor
import dev.restudio.data.logs.LogFields
import dev.restudio.data.logs.LogFilter
import dev.restudio.data.logs.LogQuery
import dev.restudio.data.logs.LogRecord
import dev.restudio.data.logs.LogSource
import dev.restudio.data.logs.LogStream
import dev.restudio.data.logs.QueryLanguage
import dev.restudio.data.logs.TimeRange
import java.time.Instant
import java.util.Base64

/**
 * The log tools of the MCP server: the streams, the fields, the search, the histogram, the top values and the records
 * around a time. Each search needs a time range, and each answer has a size limit, so that a client does not read a
 * full index by mistake.
 */
object McpLogTools {
  const val DEFAULT_RECORDS = 50
  const val MAX_RECORDS = 500
  const val MAX_VALUE_TEXT = 2000
  private const val DEFAULT_BUCKETS = 30
  private const val MAX_BUCKETS = 200
  private const val MAX_VALUES = 50
  private const val MAX_CONTEXT = 100
  private const val MAX_LISTED = 20
  private const val MAX_FULL_RECORDS = 20

  /** The tools that need only the names: the streams and the fields. */
  val NAME_TOOLS = setOf("list_log_streams", "list_log_fields")
  val ALL = NAME_TOOLS + setOf("search_logs", "log_histogram", "log_field_values", "log_context")

  fun definitions(tool: (String, String, JsonObject, Array<String>) -> JsonObject): List<JsonObject> {
    val connection = string("The id or the name of a Kibana, Graylog, Elasticsearch, OpenSearch or Grafana (Loki) connection.")
    val stream = string("The id or the title of the stream from list_log_streams. For Elasticsearch, an index pattern such as logs-* works too. " +
                        "Without it, Graylog searches all messages. Another source needs it when it has more than one stream.")
    val range = arrayOf(
      "last" to string("A range that ends now, for example 15m, 2h, 1d or 7d. Use it, or from and to."),
      "from" to string("The start: an ISO time, a local date and time such as 2026-12-18 09:30, or now-2h."),
      "to" to string("The end, in the same forms as from. The default is now."),
    )
    val query = arrayOf(
      "query" to string("The search text in the language of the stream: KQL or Lucene for Kibana and Elasticsearch, the Graylog syntax for Graylog, LogQL for Grafana Loki. Empty means all records. " +
                          "Graylog and Elasticsearch refuse a leading wildcard (field:*text*) by default. Search an exact quoted value " +
                          "(field:\"text\") or a word of the message field instead."),
      "language" to string("kql, lucene or graylog. The default is the first language of the source."),
      "filters" to JsonObject().apply {
        addProperty("type", "array")
        addProperty("description", "Exact filters. A filter without a value means that the field exists. negate inverts the filter.")
        add("items", JsonParser.parseString("""{"type":"object","properties":{"field":{"type":"string"},"value":{"type":"string"},"negate":{"type":"boolean"}},"required":["field"]}"""))
      },
    )
    return listOf(
      tool("list_log_streams", "Lists the log streams of a connection: the Kibana data views and saved searches, the Graylog streams, or the " +
           "Elasticsearch data streams and index patterns. It also gives the query languages of the source.", props("connection" to connection), arrayOf("connection")),
      tool("list_log_fields", "Lists the fields of a log stream with their types. Use the names in queries and filters.",
           props("connection" to connection, "stream" to stream), arrayOf("connection")),
      tool("search_logs", "Searches the records of a log stream in a time range, the newest first. A long value is cut at $MAX_VALUE_TEXT " +
           "characters. Give the cursor of an answer to get the next page.",
           props("connection" to connection, "stream" to stream, *range, *query,
                 "fields" to stringArray("Gives only these fields of each record. The default is all fields."),
                 "limit" to integer("The number of records. The default is $DEFAULT_RECORDS, the maximum $MAX_RECORDS."),
                 "order" to string("newest (the default) or oldest."),
                 "cursor" to string("The cursor of the last answer, for the next page."),
                 "full_values" to JsonObject().apply {
                   addProperty("type", "boolean")
                   addProperty("description", "Gives the long values in full, for example a whole stack trace. Then the maximum limit is $MAX_FULL_RECORDS.")
                 }),
           arrayOf("connection")),
      tool("log_histogram", "Counts the records of a search over time, split by the log level. Use it to find a spike before you read the records.",
           props("connection" to connection, "stream" to stream, *range, *query,
                 "buckets" to integer("About how many intervals. The default is $DEFAULT_BUCKETS, the maximum $MAX_BUCKETS."),
                 "level_field" to string("The field of the level. The default is the first of ${LogFields.LEVEL.joinToString(", ")} that the stream has.")),
           arrayOf("connection")),
      tool("log_field_values", "Gives the most frequent values of a field in a search, with their counts.",
           props("connection" to connection, "stream" to stream, "field" to string("The field name."), *range, *query,
                 "size" to integer("The number of values. The default is 10, the maximum $MAX_VALUES.")),
           arrayOf("connection", "field")),
      tool("log_context", "Gives the records just before and just after a time, like the surrounding documents of Kibana. Add filters such as " +
           "host.name or kubernetes.pod.name to stay on one machine.",
           props("connection" to connection, "stream" to stream, "time" to string("The time of the record, as search_logs gives it."),
                 "filters" to query[2].second,
                 "before" to integer("The number of older records. The default is 10, the maximum $MAX_CONTEXT."),
                 "after" to integer("The number of newer records. The default is 10, the maximum $MAX_CONTEXT."),
                 "fields" to stringArray("Gives only these fields of each record.")),
           arrayOf("connection", "stream", "time")),
    )
  }

  fun call(name: String, logs: LogSource, arguments: JsonObject): JsonElement =
    try {
      run(name, logs, arguments)
    }
    catch (e: McpToolError) {
      throw e
    }
    catch (e: Exception) {
      throw explain(e, arguments.get("query")?.takeIf { it.isJsonPrimitive }?.asString)
    }

  private fun run(name: String, logs: LogSource, arguments: JsonObject): JsonElement {
    val streamName = text(arguments, "stream")
    return when (name) {
      "list_log_streams" -> JsonObject().apply {
        add("streams", JsonArray().apply {
          logs.streams().forEach { stream ->
            add(JsonObject().apply {
              addProperty("id", stream.id)
              addProperty("title", stream.title)
              addProperty("kind", stream.kind.name.lowercase())
              if (stream.pattern.isNotEmpty() && stream.pattern != stream.title) addProperty("pattern", stream.pattern)
              if (stream.timeField.isNotEmpty()) addProperty("time_field", stream.timeField)
              if (stream.savedQuery.isNotEmpty()) addProperty("saved_query", stream.savedQuery)
            })
          }
        })
        add("languages", JsonArray().apply { logs.languages.forEach { add(it.name.lowercase()) } })
      }
      "list_log_fields" -> {
        val stream = stream(logs, streamName)
        JsonObject().apply {
          addProperty("time_field", stream.timeField)
          add("fields", JsonArray().apply {
            logs.fields(stream).forEach { field ->
              add(JsonObject().apply {
                addProperty("name", field.name)
                addProperty("type", field.type)
                if (!field.aggregatable) addProperty("aggregatable", false)
              })
            }
          })
        }
      }
      "search_logs" -> {
        val stream = stream(logs, streamName)
        val full = arguments.get("full_values")?.asBoolean == true
        val limit = (arguments.get("limit")?.asInt ?: DEFAULT_RECORDS).coerceIn(1, if (full) MAX_FULL_RECORDS else MAX_RECORDS)
        val ascending = when (text(arguments, "order")?.lowercase()) {
          null, "newest", "desc" -> false
          "oldest", "asc" -> true
          else -> throw McpToolError("order is newest or oldest.")
        }
        val query = query(logs, stream, arguments).copy(size = limit, ascending = ascending, after = text(arguments, "cursor")?.let(::decodeCursor),
                                                         fields = strings(arguments, "fields"))
        val page = logs.search(query)
        JsonObject().apply {
          page.total?.let { addProperty("total", it) }
          if (page.totalIsLowerBound) addProperty("total_is_lower_bound", true)
          addProperty("from", query.resolved.first.toString())
          addProperty("to", query.resolved.second.toString())
          add("records", JsonArray().apply { page.records.forEach { add(record(it, stream, query.fields, full)) } })
          page.next?.let { addProperty("cursor", encodeCursor(it)) }
        }
      }
      "log_histogram" -> {
        val stream = stream(logs, streamName)
        val buckets = (arguments.get("buckets")?.asInt ?: DEFAULT_BUCKETS).coerceIn(1, MAX_BUCKETS)
        val level = text(arguments, "level_field") ?: LogFields.first(LogFields.LEVEL, logs.fields(stream).map { it.name })
        val query = query(logs, stream, arguments)
        val histogram = logs.histogram(query, buckets, level)
        JsonObject().apply {
          addProperty("interval_ms", histogram.intervalMillis)
          level?.let { addProperty("level_field", it) }
          addProperty("total", histogram.buckets.sumOf { it.count })
          add("buckets", JsonArray().apply {
            histogram.buckets.forEach { bucket ->
              add(JsonObject().apply {
                addProperty("start", bucket.start.toString())
                addProperty("count", bucket.count)
                if (bucket.levels.isNotEmpty()) add("levels", JsonObject().apply { bucket.levels.forEach { (key, count) -> addProperty(key, count) } })
              })
            }
          })
        }
      }
      "log_field_values" -> {
        val stream = stream(logs, streamName)
        val field = text(arguments, "field") ?: throw McpToolError("The argument \"field\" is missing.")
        val size = (arguments.get("size")?.asInt ?: 10).coerceIn(1, MAX_VALUES)
        val values = logs.values(query(logs, stream, arguments), field, size)
        JsonObject().apply {
          addProperty("field", field)
          addProperty("total", values.total)
          addProperty("other", values.other)
          add("values", JsonArray().apply {
            values.values.forEach { (value, count) -> add(JsonObject().apply { addProperty("value", cut(value)); addProperty("count", count) }) }
          })
        }
      }
      "log_context" -> {
        val stream = stream(logs, streamName)
        val time = text(arguments, "time")?.let { TimeRange.parseTime(it) } ?: throw McpToolError("The argument \"time\" is missing or is not a time.")
        val before = (arguments.get("before")?.asInt ?: 10).coerceIn(0, MAX_CONTEXT)
        val after = (arguments.get("after")?.asInt ?: 10).coerceIn(0, MAX_CONTEXT)
        val fields = strings(arguments, "fields")
        val (older, newer) = LogContext.around(logs, stream, time, filters(arguments), before, after, fields)
        JsonObject().apply {
          add("before", JsonArray().apply { older.forEach { add(record(it, stream, fields)) } })
          add("after", JsonArray().apply { newer.forEach { add(record(it, stream, fields)) } })
        }
      }
      else -> throw McpToolError("Unknown tool: $name")
    }
  }

  /** The stream with the id or the title [name]. An Elasticsearch source also takes an index pattern. */
  /**
   * The stream [name]. Without a name, the stream with all records is the default: Graylog has it. A source with only
   * one stream uses it too. Otherwise the error lists the streams.
   */
  fun stream(logs: LogSource, name: String?): LogStream {
    val streams = logs.streams()
    if (name.isNullOrBlank()) {
      streams.firstOrNull { it.id.isEmpty() }?.let { return it }
      streams.singleOrNull()?.let { return it }
      throw McpToolError("Give the stream. The streams are: ${streams.take(MAX_LISTED).joinToString(", ") { "\"${it.title}\"" }}" +
                         (if (streams.size > MAX_LISTED) ", and ${streams.size - MAX_LISTED} more. Call list_log_streams." else "."))
    }
    streams.firstOrNull { it.id == name }?.let { return it }
    val titled = streams.filter { it.title == name }
    if (titled.size > 1) throw McpToolError("More than one stream has the title \"$name\". Use the id: ${titled.joinToString(", ") { it.id }}.")
    titled.singleOrNull()?.let { return it }
    if (QueryLanguage.KQL in logs.languages && name.isNotBlank()) return LogStream(name, name, LogStream.Kind.INDEX, name)
    throw McpToolError("No stream \"$name\". Call list_log_streams.")
  }

  /**
   * [error] with a hint when the server refused a leading wildcard. The default settings of Graylog, Elasticsearch and
   * OpenSearch refuse it, and the raw message does not say what to do.
   */
  private fun explain(error: Exception, query: String?): Exception {
    // Graylog gives only "all shards failed" for it, so the query text decides.
    val message = error.message.orEmpty()
    val leading = query != null && Regex("""(^|[\s:(])[*?][^\s]""").containsMatchIn(query)
    if (!leading) return error
    return McpToolError("$message\nThe server refuses a leading wildcard such as field:*text*. Search an exact quoted value " +
                        "(field:\"text\") or a word of the message field instead.")
  }

  private fun query(logs: LogSource, stream: LogStream, arguments: JsonObject): LogQuery {
    val language = text(arguments, "language")?.let { wanted ->
      logs.languages.firstOrNull { it.name.equals(wanted, ignoreCase = true) }
      ?: throw McpToolError("The source has the languages ${logs.languages.joinToString(", ") { it.name.lowercase() }}.")
    } ?: stream.savedLanguage?.takeIf { it in logs.languages } ?: logs.languages.first()
    val text = text(arguments, "query") ?: stream.savedQuery
    val query = LogQuery(stream, text, language, range(arguments), filters(arguments))
    return query.copy(resolved = query.range.resolve())
  }

  /** The time range of the arguments. A search without a range is refused, so that it does not read all records. */
  fun range(arguments: JsonObject, now: Instant = Instant.now()): TimeRange {
    text(arguments, "last")?.let { last ->
      val match = Regex("""(\d+)\s*([smhdw])""").matchEntire(last.trim().lowercase()) ?: throw McpToolError("last is a number and a unit, for example 15m, 2h or 7d.")
      val unit = when (match.groupValues[2]) { "s" -> 1L; "m" -> 60L; "h" -> 3600L; "d" -> 86_400L; else -> 604_800L }
      return TimeRange.Relative(match.groupValues[1].toLong() * unit)
    }
    val fromText = text(arguments, "from") ?: throw McpToolError("Give a time range: last (for example 1h), or from and to.")
    val from = TimeRange.parseTime(fromText, now) ?: throw McpToolError("from is not a time: $fromText")
    val to = text(arguments, "to")?.let { TimeRange.parseTime(it, now) ?: throw McpToolError("to is not a time: $it") } ?: now
    if (!from.isBefore(to)) throw McpToolError("from must come before to.")
    return TimeRange.Absolute(from, to)
  }

  private fun filters(arguments: JsonObject): List<LogFilter> = arguments.getAsJsonArray("filters")?.map { item ->
    val filter = item as? JsonObject ?: throw McpToolError("Each filter is an object with field, value and negate.")
    LogFilter(text(filter, "field") ?: throw McpToolError("A filter has no field."), filter.get("value")?.takeIf { !it.isJsonNull }?.asString,
              filter.get("negate")?.asBoolean ?: false)
  }.orEmpty()

  private fun record(record: LogRecord, stream: LogStream, only: List<String>, full: Boolean = false): JsonObject = JsonObject().apply {
    record.time?.let { addProperty("time", it.toString()) }
    addProperty("id", record.id)
    if (record.index.isNotEmpty()) addProperty("index", record.index)
    add("fields", JsonObject().apply {
      for ((name, value) in record.fields) {
        if (name == stream.timeField || only.isNotEmpty() && name !in only) continue
        add(name, if (full) value else if (value is JsonPrimitive && value.isString) JsonPrimitive(cut(value.asString)) else cutJson(value))
      }
    })
  }

  private fun cut(text: String) = if (text.length <= MAX_VALUE_TEXT) text else text.take(MAX_VALUE_TEXT) + "… [${text.length - MAX_VALUE_TEXT} more characters]"

  private fun cutJson(value: JsonElement): JsonElement {
    val json = value.toString()
    return if (json.length <= MAX_VALUE_TEXT) value else JsonPrimitive(cut(json))
  }

  fun encodeCursor(cursor: LogCursor): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(JsonObject().apply {
      add("sort", JsonArray().apply { cursor.sortValues.forEach { add(it) } })
      addProperty("offset", cursor.offset)
    }.toString().toByteArray())

  fun decodeCursor(text: String): LogCursor = runCatching {
    val json = JsonParser.parseString(String(Base64.getUrlDecoder().decode(text))).asJsonObject
    LogCursor(json.getAsJsonArray("sort").toList(), json.get("offset").asInt)
  }.getOrElse { throw McpToolError("The cursor is not a cursor of search_logs.") }

  private fun text(arguments: JsonObject, name: String): String? = arguments.get(name)?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }

  private fun strings(arguments: JsonObject, name: String): List<String> = arguments.getAsJsonArray(name)?.map { it.asString }.orEmpty()

  private fun props(vararg entries: Pair<String, JsonObject>) = JsonObject().apply { entries.forEach { (name, schema) -> add(name, schema) } }

  private fun string(description: String) = JsonObject().apply {
    addProperty("type", "string")
    addProperty("description", description)
  }

  private fun integer(description: String) = JsonObject().apply {
    addProperty("type", "integer")
    addProperty("description", description)
  }

  private fun stringArray(description: String) = JsonObject().apply {
    addProperty("type", "array")
    add("items", JsonParser.parseString("""{"type":"string"}"""))
    addProperty("description", description)
  }
}
