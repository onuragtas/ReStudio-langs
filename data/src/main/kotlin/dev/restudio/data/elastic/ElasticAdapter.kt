package dev.restudio.data.elastic

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import dev.restudio.data.DataBundle
import dev.restudio.data.api.CompletionModel
import dev.restudio.data.api.DataAdapter
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.EditTarget
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.RowEdit
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.TlsMode
import dev.restudio.data.model.TlsSupport
import dev.restudio.data.logs.ElasticLogs
import dev.restudio.data.logs.LogSession
import dev.restudio.data.logs.LogSource
import dev.restudio.data.types.ColumnType
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.util.Base64
import javax.net.ssl.HttpsURLConnection

/**
 * Connects to Elasticsearch or OpenSearch through the REST API. The host field takes a host name or a full URL, for
 * example `https://search.example.com`, or a comma-separated list of them. The user and the password go as HTTP basic authentication.
 */
class ElasticAdapter : DataAdapter {
  override fun connect(config: ConnectionConfig, password: String?): DataSession {
    val bases = bases(config)
    val client = ElasticClient(bases, authorization(config.user, password), config.tlsMode, config.tlsCaFile)
    client.request("GET", "/", null)
    return ElasticSession(client)
  }

  companion object {
    /** The base URLs of the host field: a host name or a full URL, or a comma-separated list of them. */
    fun bases(config: ConnectionConfig): List<String> {
      val scheme = if (config.tlsMode == TlsMode.DISABLE) "http" else "https"
      return config.host.split(',').map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.map { node ->
        if (node.startsWith("http://") || node.startsWith("https://")) node
        else ConnectionConfig.parseEndpoints(node, config.port).single().let { (host, port) -> "$scheme://$host:$port" }
      }
    }

    /**
     * The `Authorization` header: HTTP basic authentication with a user, or an API key in the password field without a
     * user. Elasticsearch and Kibana take an API key as `ApiKey <key>`.
     */
    fun authorization(user: String, password: String?): String? = when {
      user.isNotEmpty() -> "Basic " + Base64.getEncoder().encodeToString("$user:${password.orEmpty()}".toByteArray())
      !password.isNullOrEmpty() -> "ApiKey $password"
      else -> null
    }
  }
}

/** Sends one REST request to Elasticsearch, directly or through Kibana. */
interface ElasticTransport {
  /** The JSON body of the answer. A status of 400 or more throws the error reason of the body. */
  fun request(method: String, path: String, body: String?): JsonElement

  /** Stops the request that runs now. Another thread calls it. */
  fun cancel() = Unit
}

/**
 * A small REST client. Each request opens its own HTTP connection; the JDK keeps the connections alive.
 *
 * With more than one node in [bases], a request that cannot connect goes to the next node. The client then stays on
 * that node.
 */
class ElasticClient(
  private val bases: List<String>,
  private val auth: String?,
  private val tlsMode: TlsMode,
  private val caFile: String,
  /** More headers of each request, for example the `kbn-xsrf` header of Kibana. */
  private val headers: Map<String, String> = emptyMap(),
) : ElasticTransport {
  private val sslContext by lazy { TlsSupport.sslContext(tlsMode, caFile) }

  @Volatile
  private var current = 0

  @Volatile
  private var running: HttpURLConnection? = null

  /** The base URL of the node that answered last. */
  val base: String get() = bases[current]

  override fun cancel() {
    running?.disconnect()
  }

  override fun request(method: String, path: String, body: String?): JsonElement {
    require(bases.isNotEmpty()) { DataBundle.message("elastic.error.host") }
    var failure: java.io.IOException? = null
    for (attempt in bases.indices) {
      val index = (current + attempt) % bases.size
      try {
        return request(bases[index], method, path, body).also { current = index }
      }
      catch (e: java.net.ConnectException) {
        failure = e
      }
      catch (e: java.net.SocketTimeoutException) {
        // A read timeout can come after the server ran the request, so only a connect timeout goes to the next node.
        if (e.message?.contains("connect", ignoreCase = true) != true) throw e
        failure = e
      }
      catch (e: java.net.UnknownHostException) {
        failure = e
      }
    }
    throw failure!!
  }

  private fun request(base: String, method: String, path: String, body: String?): JsonElement {
    val connection = URI.create(base + (if (path.startsWith("/")) path else "/$path")).toURL().openConnection() as HttpURLConnection
    try {
      if (connection is HttpsURLConnection) {
        connection.sslSocketFactory = sslContext.socketFactory
        connection.hostnameVerifier = TlsSupport.hostnameVerifier(tlsMode)
      }
      connection.requestMethod = method
      connection.connectTimeout = 10_000
      connection.readTimeout = 60_000
      connection.setRequestProperty("Accept", "application/json")
      auth?.let { connection.setRequestProperty("Authorization", it) }
      headers.forEach(connection::setRequestProperty)
      running = connection
      if (body != null && body.isNotBlank()) {
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", if (path.contains("_bulk")) "application/x-ndjson" else "application/json")
        connection.outputStream.use { it.write(body.toByteArray()) }
      }
      val status = connection.responseCode
      val stream = if (status >= 400) connection.errorStream else connection.inputStream
      val text = stream?.use { it.readBytes().decodeToString() }.orEmpty()
      val json = if (text.isBlank()) JsonNull.INSTANCE else runCatching { JsonParser.parseString(text) }.getOrElse { JsonPrimitive(text) }
      if (status >= 400) throw IllegalStateException(DataBundle.message("elastic.error", status, reason(json) ?: text.take(500)))
      return json
    }
    finally {
      running = null
      connection.disconnect()
    }
  }

  private fun reason(json: JsonElement): String? {
    val error = (json as? JsonObject)?.get("error") ?: return (json as? JsonObject)?.get("message")?.takeIf { it is JsonPrimitive }?.asString
    // Kibana gives {"statusCode": 400, "error": "Bad Request", "message": "..."}.
    if (error is JsonPrimitive) return listOfNotNull(error.asString, json.asJsonObject.get("message")?.takeIf { it is JsonPrimitive }?.asString).joinToString(": ")
    val obj = error as? JsonObject ?: return null
    val root = obj.getAsJsonArray("root_cause")?.firstOrNull() as? JsonObject
    return listOfNotNull(obj.get("type")?.asString, (root ?: obj).get("reason")?.takeIf { !it.isJsonNull }?.asString).joinToString(": ")
  }
}

/**
 * The tree shows the indices with their fields. The console takes the requests of the Kibana Dev Tools:
 *
 * ```
 * GET /orders/_search
 * {"query": {"match": {"status": "paid"}}}
 * ```
 *
 * A search result is a table with one row for each hit. The `_source` fields of a hit can change.
 */
open class ElasticSession(internal val client: ElasticTransport) : DataSession, LogSession {
  override val logs: LogSource by lazy { ElasticLogs(client, ::indices) }

  override val consoleExtension: String = "es"

  override fun children(parent: DataNode?): List<DataNode> = when (parent?.kind) {
    null -> indices().map { (name, detail) -> DataNode(NodeKind.COLLECTION, name, mapOf(INDEX to name), detail) }
    NodeKind.COLLECTION -> fields(parent.path.getValue(INDEX)).map { (name, type) -> DataNode(NodeKind.COLUMN, name, parent.path, type, leaf = true) }
    else -> emptyList()
  }

  internal fun indices(): List<Pair<String, String>> {
    val rows = client.request("GET", "/_cat/indices?format=json&h=index,docs.count,store.size,health", null).asJsonArray
    return rows.map { it.asJsonObject }
      .map { it.string("index")!! to DataBundle.message("elastic.index.detail", it.string("docs.count") ?: "0", it.string("store.size") ?: "-", it.string("health") ?: "-") }
      .sortedWith(compareBy({ it.first.startsWith(".") }, { it.first }))
  }

  /** The fields of the index mapping, with a dot path for an object field, for example `address.city`. */
  private fun fields(index: String): List<Pair<String, String>> {
    val mappings = client.request("GET", "/${encode(index)}/_mapping", null).asJsonObject
    val result = mutableListOf<Pair<String, String>>()
    fun walk(properties: JsonObject?, prefix: String) {
      properties?.entrySet()?.forEach { (name, value) ->
        val field = value.asJsonObject
        val type = field.string("type") ?: "object"
        result += "$prefix$name" to type
        walk(field.getAsJsonObject("properties"), "$prefix$name.")
      }
    }
    mappings.entrySet().forEach { (_, value) -> walk(value.asJsonObject.getAsJsonObject("mappings")?.getAsJsonObject("properties"), "") }
    return result.distinct()
  }

  override fun previewQuery(node: DataNode): String? {
    if (node.kind != NodeKind.COLLECTION) return null
    return "GET /${node.path.getValue(INDEX)}/_search\n{\"size\": $PREVIEW, \"query\": {\"match_all\": {}}}"
  }

  override fun execute(text: String): QueryResult {
    val start = System.nanoTime()
    val request = ElasticRequest.parse(text)
    val json = client.request(request.method, request.path, request.body)
    val millis = (System.nanoTime() - start) / 1_000_000
    return toResult(json, millis)
  }

  internal fun toResult(json: JsonElement, millis: Long): QueryResult {
    val hits = (json as? JsonObject)?.getAsJsonObject("hits")?.getAsJsonArray("hits")
    if (hits != null) return hitsTable(hits, json.asJsonObject, millis)
    if (json is JsonArray && json.all { it is JsonObject }) {
      val columns = LinkedHashSet<String>()
      json.forEach { columns += it.asJsonObject.keySet() }
      val rows = json.take(MAX_ROWS).map { row -> columns.map { show(row.asJsonObject.get(it)) } }
      return QueryResult.Table(columns.toList(), rows, json.size() > MAX_ROWS, millis)
    }
    if (json is JsonObject) {
      val rows = json.entrySet().map { (key, value) -> listOf(key, show(value)) }
      return QueryResult.Table(listOf("key", "value"), rows, false, millis)
    }
    return QueryResult.Message(show(json) ?: "", millis)
  }

  /** The types of the fields of [index], or no types when the user cannot read the mapping. */
  private fun types(index: String): Map<String, ColumnType> = runCatching {
    val mapping = client.request("GET", "/${encode(index)}/_mapping", null).asJsonObject.entrySet().single().value.asJsonObject
    ElasticTypes.of(mapping.getAsJsonObject("mappings")?.getAsJsonObject("properties"))
  }.getOrDefault(emptyMap())

  private fun hitsTable(hits: JsonArray, response: JsonObject, millis: Long): QueryResult.Table {
    val sourceColumns = LinkedHashSet<String>()
    hits.forEach { hit -> hit.asJsonObject.getAsJsonObject("_source")?.keySet()?.let { sourceColumns += it } }
    val columns = listOf("_index", "_id", "_score") + sourceColumns
    val rows = hits.take(MAX_ROWS).map { element ->
      val hit = element.asJsonObject
      val source = hit.getAsJsonObject("_source")
      listOf(hit.string("_index"), hit.string("_id"), show(hit.get("_score"))) + sourceColumns.map { show(source?.get(it)) }
    }
    val total = response.getAsJsonObject("hits")?.get("total")?.let { if (it is JsonObject) it.get("value")?.asLong else it.asLong } ?: rows.size.toLong()
    // When all hits come from one index, a new row goes to that index.
    val indices = hits.mapNotNull { it.asJsonObject.string("_index") }.distinct()
    val index = indices.singleOrNull()
    val types = if (indices.size <= MAX_TYPED_INDICES) indices.associateWith(::types) else emptyMap()
    val rowTypes = hits.take(MAX_ROWS).map { element ->
      val hit = element.asJsonObject
      val source = hit.getAsJsonObject("_source")
      val fields = types[hit.string("_index")].orEmpty()
      List(META_COLUMNS.size) { null } + sourceColumns.map { ElasticTypes.cell(fields[it], source?.get(it)) }
    }
    val target = EditTarget(listOf("_index", "_id"), sourceColumns, listOfNotNull(index?.let { INDEX to it }).toMap(), canInsert = index != null,
                            types[index].orEmpty(), rowTypes)
    return QueryResult.Table(columns, rows, total > rows.size, millis, target)
  }

  /**
   * Updates a hit with a partial document and deletes a hit by its id. Each request refreshes the index, so the next
   * search sees the change. All the cell texts are read before the first request, so a bad value writes nothing.
   */
  override fun applyEdits(target: EditTarget, edits: List<RowEdit>): Int {
    val documents = edits.map { edit ->
      val document = JsonObject()
      when (edit) {
        is RowEdit.Update -> edit.changes.forEach { (field, text) -> document.add(field, ElasticTypes.value(edit.types[field], text)) }
        is RowEdit.Insert -> edit.values.filterKeys { it !in META_COLUMNS }.forEach { (field, text) -> document.add(field, ElasticTypes.value(target.types[field], text)) }
        is RowEdit.Delete -> Unit
      }
      document
    }
    for ((edit, document) in edits.zip(documents)) {
      when (edit) {
        is RowEdit.Update -> update(edit, document)
        is RowEdit.Delete -> client.request("DELETE", "${path(edit, "_doc")}?refresh=true", null)
        is RowEdit.Insert -> insert(target, edit, document)
      }
    }
    return edits.size
  }

  /** The path of the document of [edit] for the [endpoint] `_doc` or `_update`. */
  private fun path(edit: RowEdit, endpoint: String): String = "/${encode(edit.key.getValue("_index")!!)}/$endpoint/${encode(edit.key.getValue("_id")!!)}"

  /**
   * A partial document merges an object with the old object, so a removed key stays. A change of an object writes the whole
   * document, and the server refuses it when another user changed the document after the read.
   */
  private fun update(edit: RowEdit.Update, changes: JsonObject) {
    if (changes.entrySet().none { it.value is JsonObject }) {
      client.request("POST", "${path(edit, "_update")}?refresh=true", JsonObject().apply { add("doc", changes) }.toString())
      return
    }
    val path = path(edit, "_doc")
    val old = client.request("GET", path, null).asJsonObject
    val source = old.getAsJsonObject("_source")
    changes.entrySet().forEach { (field, value) -> source.add(field, value) }
    client.request("PUT", "$path?refresh=true&if_seq_no=${old.get("_seq_no")}&if_primary_term=${old.get("_primary_term")}", source.toString())
  }

  /** Adds a new row as a document. The `_index` cell or the index of the result is the index; an empty `_id` lets the server make one. */
  private fun insert(target: EditTarget, edit: RowEdit.Insert, source: JsonObject) {
    val index = edit.values["_index"]?.takeIf { it.isNotBlank() } ?: target.handle[INDEX] ?: error(DataBundle.message("elastic.error.index"))
    val id = edit.values["_id"]?.takeIf { it.isNotBlank() }
    if (id == null) client.request("POST", "/${encode(index)}/_doc?refresh=true", source.toString())
    else client.request("PUT", "/${encode(index)}/_doc/${encode(id)}?refresh=true", source.toString())
  }

  override fun completionModel(): CompletionModel {
    val tables = indices().filterNot { it.first.startsWith(".") }.take(MAX_COMPLETION_INDICES).map { (name, _) ->
      CompletionModel.TableInfo(null, name, runCatching { fields(name).map { it.first } }.getOrDefault(emptyList()))
    }
    return CompletionModel(tables, KEYWORDS)
  }

  override fun close() = Unit

  override fun cancel() = client.cancel()

  private fun show(value: JsonElement?): String? = when {
    value == null || value.isJsonNull -> null
    value is JsonPrimitive -> value.asString
    else -> COMPACT.toJson(value)
  }

  private fun JsonObject.string(name: String): String? = get(name)?.takeIf { !it.isJsonNull }?.asString

  private fun encode(text: String) = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

  companion object {
    const val MAX_ROWS = 500
    const val PREVIEW = 100
    private const val MAX_COMPLETION_INDICES = 200

    /** Each index needs one request for its types. */
    private const val MAX_TYPED_INDICES = 10
    const val INDEX = "index"
    private val META_COLUMNS = setOf("_index", "_id", "_score")
    private val COMPACT = GsonBuilder().disableHtmlEscaping().create()

    /** The request words and the query DSL words that the console completion offers. */
    val KEYWORDS = listOf(
      "GET", "POST", "PUT", "DELETE", "HEAD", "_search", "_count", "_doc", "_update", "_bulk", "_mapping", "_settings",
      "_cat/indices", "_cat/health", "_cluster/health", "_aliases", "query", "match", "match_all", "match_phrase", "term",
      "terms", "range", "bool", "must", "should", "must_not", "filter", "exists", "prefix", "wildcard", "size", "from",
      "sort", "aggs", "_source", "gte", "lte", "gt", "lt",
    )
  }
}

/** One console request: the method line and the JSON body below it. */
data class ElasticRequest(val method: String, val path: String, val body: String?) {
  companion object {
    val METHODS = setOf("GET", "POST", "PUT", "DELETE", "HEAD", "PATCH")

    fun parse(text: String): ElasticRequest {
      val lines = text.trim().lines()
      val first = lines.first().trim().split(Regex("\\s+"), limit = 2)
      val method = first[0].uppercase()
      require(method in METHODS && first.size == 2) { DataBundle.message("elastic.error.syntax") }
      val body = lines.drop(1).joinToString("\n").trim().ifEmpty { null }
      return ElasticRequest(method, first[1], body)
    }
  }
}
