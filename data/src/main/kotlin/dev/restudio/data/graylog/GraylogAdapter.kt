package dev.restudio.data.graylog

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
import dev.restudio.data.logs.FieldValues
import dev.restudio.data.logs.LogCursor
import dev.restudio.data.logs.LogField
import dev.restudio.data.logs.LogFilter
import dev.restudio.data.logs.LogHistogram
import dev.restudio.data.logs.LogHistograms
import dev.restudio.data.logs.LogPage
import dev.restudio.data.logs.LogQuery
import dev.restudio.data.logs.LogRecord
import dev.restudio.data.logs.LogSession
import dev.restudio.data.logs.LogSource
import dev.restudio.data.logs.LogStream
import dev.restudio.data.logs.QueryLanguage
import dev.restudio.data.logs.TimeRange
import dev.restudio.data.model.ConnectionConfig
import java.net.URLEncoder
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64

/**
 * Connects to the REST API of Graylog 5 or later. The host field takes a host name or the URL of the web interface.
 * Without a user, the password field is an access token of Graylog.
 */
class GraylogAdapter : DataAdapter {
  override fun connect(config: ConnectionConfig, password: String?): DataSession {
    val auth = when {
      config.user.isNotEmpty() -> ElasticAdapter.authorization(config.user, password)
      !password.isNullOrEmpty() -> "Basic " + Base64.getEncoder().encodeToString("$password:token".toByteArray())
      else -> null
    }
    val bases = ElasticAdapter.bases(config).map { base -> if (base.endsWith("/api")) base.removeSuffix("/api") else base }
    val client = ElasticClient(bases, auth, config.tlsMode, config.tlsCaFile, mapOf("X-Requested-By" to "ReStudio"))
    val system = client.request("GET", "/api/system", null).asJsonObject
    return GraylogSession(client, system.get("version")?.asString.orEmpty())
  }
}

/** The tree of a Graylog connection: the streams. A stream opens in the log view. Graylog has no console. */
class GraylogSession(private val client: ElasticClient, val version: String) : DataSession, LogSession {
  override val logs: GraylogLogs = GraylogLogs(client)
  val dashboards = GraylogDashboards(client)
  override val consoleExtension: String = "txt"

  /** The streams, then a folder with the dashboards. */
  override fun children(parent: DataNode?): List<DataNode> = when {
    parent == null -> logs.streams().map { DataNode(NodeKind.VIEW, it.title, mapOf(STREAM to it.id), leaf = true) } +
                      DataNode(NodeKind.FOLDER, DataBundle.message("graylog.node.dashboards"), mapOf(FOLDER to DASHBOARDS))
    parent.path[FOLDER] == DASHBOARDS -> dashboards.list().map {
      DataNode(NodeKind.OTHER, it.title, mapOf(DASHBOARD to it.id), detail = it.description.lineSequence().firstOrNull()?.take(80), leaf = true)
    }
    else -> emptyList()
  }

  override fun execute(text: String): QueryResult = throw UnsupportedOperationException(DataBundle.message("graylog.error.console"))

  override fun previewQuery(node: DataNode): String? = null

  override fun cancel() = client.cancel()

  override fun close() = Unit

  companion object {
    const val STREAM = "logStream"
    const val DASHBOARD = "graylogDashboard"
    private const val FOLDER = "graylogFolder"
    private const val DASHBOARDS = "dashboards"
  }
}

/**
 * The log records of Graylog. The search uses the universal search API, because it gives all the fields of a message and
 * the number of all results. The histogram and the field values use the aggregation API of Graylog 5.
 */
class GraylogLogs(private val client: ElasticClient) : LogSource {
  override val languages: List<QueryLanguage> = listOf(QueryLanguage.GRAYLOG)

  override fun streams(): List<LogStream> {
    val streams = client.request("GET", "/api/streams", null).asJsonObject.getAsJsonArray("streams").map { it.asJsonObject }
      .filter { it.get("disabled")?.asBoolean != true }
      .map { LogStream(it.get("id").asString, it.get("title").asString, LogStream.Kind.STREAM, timeField = TIME) }
      .sortedWith(compareBy({ !it.id.startsWith("0000000000000000000000") }, { it.title.lowercase() }))
    return listOf(LogStream(ALL, DataBundle.message("graylog.stream.all"), LogStream.Kind.STREAM, timeField = TIME)) + streams
  }

  override fun fields(stream: LogStream): List<LogField> {
    // A failed field list must not stop the log view. The fields of the newest messages then give the list.
    val known = runCatching { knownFields(stream) }.getOrDefault(emptyList())
    // Graylog reads the field types from the index mappings every few minutes, so a new field is missing for some time.
    // The fields of the newest messages fill the gap.
    val names = known.map { it.name }.toSet()
    val recent = runCatching {
      search(LogQuery(stream, "", QueryLanguage.GRAYLOG, TimeRange.Relative(RECENT_SECONDS), size = RECENT_MESSAGES)).records
        .flatMap { it.fields.keys }.distinct().filter { it !in names }.map { LogField(it, "unknown", true) }
    }.getOrDefault(emptyList())
    return (known + recent).filterNot { it.name in HIDDEN }.sortedBy { it.name }
  }

  /** The fields of the index mappings. An entry without a name is skipped; a type or a property can be null. */
  private fun knownFields(stream: LogStream): List<LogField> {
    val body = JsonObject().apply { add("streams", streams(stream)) }
    val list = runCatching { client.request("POST", "/api/views/fields", body.toString()) }.getOrElse { client.request("GET", "/api/views/fields", null) }
    return fieldsOf(list)
  }

  override fun search(query: LogQuery): LogPage {
    val start = System.nanoTime()
    val (from, to) = query.resolved
    val offset = query.after?.offset ?: 0
    val url = buildString {
      append("/api/search/universal/absolute?query=").append(encode(queryText(query)))
      append("&from=").append(encode(time(from))).append("&to=").append(encode(time(to)))
      append("&limit=").append(query.size).append("&offset=").append(offset)
      append("&sort=").append(encode("$TIME:${if (query.ascending) "asc" else "desc"}"))
      if (query.stream.id != ALL) append("&filter=").append(encode("streams:${query.stream.id}"))
      if (query.fields.isNotEmpty()) append("&fields=").append(encode((query.fields + TIME).distinct().joinToString(",")))
      append("&decorate=true")
    }
    val response = client.request("GET", url, null).asJsonObject
    val records = response.getAsJsonArray("messages").map { item ->
      val message = item.asJsonObject.getAsJsonObject("message")
      val fields = LinkedHashMap<String, JsonElement>()
      message.entrySet().filter { it.key !in HIDDEN }.forEach { (key, value) -> fields[key] = value }
      LogRecord(message.get("_id")?.asString.orEmpty(), item.asJsonObject.get("index")?.asString.orEmpty(),
                message.get(TIME)?.takeIf { it is JsonPrimitive }?.asString?.let { runCatching { Instant.parse(it) }.getOrNull() }, fields)
    }
    val total = response.get("total_results")?.asLong
    val nextOffset = offset + records.size
    val next = if (records.size == query.size && (total == null || nextOffset < total) && nextOffset + query.size <= MAX_WINDOW) LogCursor(offset = nextOffset) else null
    return LogPage(records, total, next, (System.nanoTime() - start) / 1_000_000)
  }

  override fun histogram(query: LogQuery, buckets: Int, levelField: String?): LogHistogram {
    val (from, to) = query.resolved
    val interval = LogHistograms.interval(from, to, buckets)
    val groups = JsonArray().apply {
      add(JsonObject().apply { addProperty("field", TIME); addProperty("timeunit", LogHistograms.graylogUnit(interval)) })
      if (levelField != null) add(JsonObject().apply { addProperty("field", levelField); addProperty("limit", 10) })
    }
    val rows = aggregate(query, groups)
    val byStart = LinkedHashMap<Instant, MutableMap<String, Long>>()
    val total = HashMap<Instant, Long>()
    for (row in rows) {
      val start = Instant.parse(row[0].asString)
      val count = row.last().asLong
      total[start] = (total[start] ?: 0) + count
      if (levelField != null) byStart.getOrPut(start) { LinkedHashMap() }[row[1].asString] = count
    }
    // Graylog gives only the intervals with records. The view needs the empty ones too.
    val first = Instant.ofEpochMilli(from.toEpochMilli() / interval * interval)
    val list = generateSequence(first) { it.plusMillis(interval) }.takeWhile { it < to }.map { start ->
      LogHistogram.Bucket(start, total[start] ?: 0, byStart[start].orEmpty())
    }.toList()
    return LogHistogram(interval, list)
  }

  override fun values(query: LogQuery, field: String, size: Int): FieldValues {
    val rows = aggregate(query, JsonArray().apply { add(JsonObject().apply { addProperty("field", field); addProperty("limit", size) }) })
    val values = rows.map { it[0].asString to it.last().asLong }
    val total = search(query.copy(size = 1, after = null, fields = listOf(field))).total ?: values.sumOf { it.second }
    return FieldValues(field, values, total, (total - values.sumOf { it.second }).coerceAtLeast(0))
  }

  override fun browserUrl(query: LogQuery): String {
    val (from, to) = query.resolved
    val range = if (query.range is TimeRange.Relative) "rangetype=relative&relative=${query.range.seconds}"
                else "rangetype=absolute&from=${encode(time(from))}&to=${encode(time(to))}"
    val path = if (query.stream.id == ALL) "/search" else "/streams/${query.stream.id}/search"
    return client.base + path + "?q=" + encode(queryText(query)) + "&" + range
  }

  override fun cancel() = client.cancel()

  /** True after the aggregation API refused a request. Then the session uses the views search API. */
  @Volatile
  private var viewsOnly = false

  /**
   * Counts the records of [query] in the [groups]. Each row has the group keys and the count. The aggregation API of
   * Graylog is short, but the time group came only in 6.3.7 and 7.0.1, and the API itself only in 5.2. When the server
   * refuses the request, the views search API does the work, as the search page of Graylog does.
   */
  private fun aggregate(query: LogQuery, groups: JsonArray): List<List<JsonElement>> {
    if (!viewsOnly) {
      try {
        return scriptingAggregate(query, groups)
      }
      // The transport gives an HTTP error status as IllegalStateException. A cancel or a lost connection is another error.
      catch (e: IllegalStateException) {
        viewsOnly = true
        try {
          return pivot(query, groups)
        }
        catch (second: Exception) {
          viewsOnly = false
          second.addSuppressed(e)
          throw second
        }
      }
    }
    return pivot(query, groups)
  }

  /** [aggregate] through the views search API. Graylog 5.0 and later have it. */
  private fun pivot(query: LogQuery, groups: JsonArray): List<List<JsonElement>> {
    val (from, to) = query.resolved
    val rowGroups = JsonArray().apply {
      for (group in groups.map { it.asJsonObject }) {
        add(JsonObject().apply {
          val unit = group.get("timeunit")?.asString
          addProperty("type", if (unit != null) "time" else "values")
          addProperty("field", group.get("field").asString)
          if (unit != null) add("interval", JsonObject().apply { addProperty("type", "timeunit"); addProperty("timeunit", unit) })
          else addProperty("limit", group.get("limit")?.asInt ?: 10)
        })
      }
    }
    val body = JsonObject().apply {
      add("queries", JsonArray().apply {
        add(JsonObject().apply {
          addProperty("id", "q")
          add("query", JsonObject().apply { addProperty("type", "elasticsearch"); addProperty("query_string", queryText(query)) })
          add("timerange", JsonObject().apply { addProperty("type", "absolute"); addProperty("from", time(from)); addProperty("to", time(to)) })
          if (query.stream.id != ALL) {
            add("filter", JsonObject().apply {
              addProperty("type", "or")
              add("filters", JsonArray().apply { add(JsonObject().apply { addProperty("type", "stream"); addProperty("id", query.stream.id) }) })
            })
          }
          add("search_types", JsonArray().apply {
            add(JsonObject().apply {
              addProperty("id", "p")
              addProperty("type", "pivot")
              add("row_groups", rowGroups)
              add("column_groups", JsonArray())
              add("series", JsonArray().apply { add(JsonObject().apply { addProperty("type", "count"); addProperty("id", "count()") }) })
              addProperty("rollup", false)
            })
          })
        })
      })
    }
    val response = client.request("POST", "/api/views/search/sync", body.toString()).asJsonObject
    val result = response.getAsJsonObject("results")?.getAsJsonObject("q")
    val errors = result?.getAsJsonArray("errors")?.takeIf { it.size() > 0 }
    if (errors != null) {
      throw IllegalStateException(errors.joinToString("; ") { it.asJsonObject.get("description")?.asString ?: it.toString() })
    }
    val rows = result?.getAsJsonObject("search_types")?.getAsJsonObject("p")?.getAsJsonArray("rows") ?: JsonArray()
    return rows.map { it.asJsonObject }.filter { it.get("source")?.asString == "leaf" }.mapNotNull { row ->
      // Graylog marks the value of a leaf row as a rollup too, so the series id finds the count.
      val count = row.getAsJsonArray("values").map { it.asJsonObject }.firstOrNull { it.getAsJsonArray("key")?.lastOrNull()?.asString == "count()" }?.get("value")
                  ?: return@mapNotNull null
      row.getAsJsonArray("key").toList() + count
    }
  }

  private fun scriptingAggregate(query: LogQuery, groups: JsonArray): List<List<JsonElement>> {
    val (from, to) = query.resolved
    val body = JsonObject().apply {
      addProperty("query", queryText(query))
      if (query.stream.id != ALL) add("streams", streams(query.stream))
      add("timerange", JsonObject().apply { addProperty("type", "absolute"); addProperty("from", time(from)); addProperty("to", time(to)) })
      add("group_by", groups)
      add("metrics", JsonArray().apply { add(JsonObject().apply { addProperty("function", "count") }) })
    }
    val response = client.request("POST", "/api/search/aggregate", body.toString()).asJsonObject
    return response.getAsJsonArray("datarows").map { it.asJsonArray.toList() }
  }

  private fun streams(stream: LogStream) = JsonArray().apply { if (stream.id != ALL) add(stream.id) }

  companion object {
    const val ALL = ""
    const val TIME = "timestamp"

    private const val RECENT_SECONDS = 86_400L
    private const val RECENT_MESSAGES = 200

    /** Graylog pages with an offset; OpenSearch gives no more than 10,000 results of one search. */
    private const val MAX_WINDOW = 10_000

    /** The internal fields of Graylog. The view does not show them. */
    private val HIDDEN = setOf("gl2_accounted_message_size", "gl2_processing_duration_ms", "gl2_second_sort_field", "gl2_message_id")

    /** The fields in a response of `/api/views/fields`. An entry without a name is skipped. */
    fun fieldsOf(list: JsonElement): List<LogField> = (list as? JsonArray ?: return emptyList()).mapNotNull { element ->
      val field = element as? JsonObject ?: return@mapNotNull null
      val name = text(field.get("name"))?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
      val type = field.get("type") as? JsonObject
      val properties = (type?.get("properties") as? JsonArray)?.mapNotNull(::text).orEmpty()
      LogField(name, text(type?.get("type")) ?: "string", "enumerable" in properties)
    }

    private fun text(element: JsonElement?): String? = (element as? JsonPrimitive)?.asString

    /** The query text of Graylog: the text of the user and the filters. */
    fun queryText(query: LogQuery): String {
      val parts = ArrayList<String>()
      if (query.text.isNotBlank()) parts += if (query.filters.any { it.enabled }) "(${query.text})" else query.text
      for (filter in query.filters.filter { it.enabled }) {
        val condition = if (filter.value == null) "_exists_:${escapeField(filter.field)}" else "${escapeField(filter.field)}:\"${escapeValue(filter.value)}\""
        parts += if (filter.negate) "NOT $condition" else condition
      }
      return parts.joinToString(" AND ").ifEmpty { "*" }
    }

    fun filterText(filter: LogFilter): String = queryText(LogQuery(LogStream("", "", LogStream.Kind.STREAM), "", QueryLanguage.GRAYLOG, TimeRange.Relative(60), listOf(filter)))

    private fun escapeField(name: String) = name.replace(Regex("""([+\-=&|><!(){}\[\]^"~*?:\\/ ])"""), "\\\\$1")
    private fun escapeValue(value: String) = value.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun time(instant: Instant) = instant.truncatedTo(ChronoUnit.MILLIS).toString().let { if (it.contains('.')) it else it.removeSuffix("Z") + ".000Z" }
    private fun encode(text: String) = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")
  }
}
