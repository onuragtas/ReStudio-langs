package dev.restudio.data.kibana

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataAdapter
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.elastic.ElasticAdapter
import dev.restudio.data.elastic.ElasticClient
import dev.restudio.data.elastic.ElasticSession
import dev.restudio.data.elastic.ElasticTransport
import dev.restudio.data.logs.ElasticLogs
import dev.restudio.data.logs.LogFilter
import dev.restudio.data.logs.LogQuery
import dev.restudio.data.logs.LogSource
import dev.restudio.data.logs.LogStream
import dev.restudio.data.logs.QueryLanguage
import dev.restudio.data.logs.TimeRange
import dev.restudio.data.model.ConnectionConfig
import java.net.URLEncoder

/**
 * Connects to Kibana or OpenSearch Dashboards. The user does not need an address of Elasticsearch: each Elasticsearch
 * request goes through the Kibana server. The database field is the Kibana space; empty means the default space.
 */
class KibanaAdapter : DataAdapter {
  override fun connect(config: ConnectionConfig, password: String?): DataSession {
    val space = config.database.trim().takeIf { it.isNotEmpty() && it != "default" }?.let { "/s/" + URLEncoder.encode(it, Charsets.UTF_8) }.orEmpty()
    val api = ElasticClient(ElasticAdapter.bases(config).map { it + space }, ElasticAdapter.authorization(config.user, password), config.tlsMode, config.tlsCaFile, HEADERS)
    val status = api.request("GET", "/api/status", null).asJsonObject
    val version = status.getAsJsonObject("version")?.get("number")?.asString.orEmpty()
    return KibanaSession(KibanaApi(api), version)
  }

  companion object {
    /**
     * `kbn-xsrf` and `osd-xsrf` allow a change through the API. Kibana 9 serves its console proxy only to a request with
     * `x-elastic-internal-origin`.
     */
    val HEADERS = mapOf("kbn-xsrf" to "true", "osd-xsrf" to "true", "x-elastic-internal-origin" to "Kibana")
  }
}

/**
 * The Kibana API, and the Elasticsearch requests through Kibana. An Elasticsearch request goes to the console proxy of
 * Kibana (the user needs the Dev Tools privilege). When Kibana refuses the proxy, a search goes to the search API of
 * Discover.
 */
class KibanaApi(val client: ElasticClient) : ElasticTransport {
  @Volatile
  private var proxyRefused = false

  override fun request(method: String, path: String, body: String?): JsonElement {
    if (!proxyRefused) {
      try {
        val url = "/api/console/proxy?path=" + URLEncoder.encode(path, Charsets.UTF_8) + "&method=" + method
        return client.request("POST", url, body ?: "")
      }
      catch (e: IllegalStateException) {
        if (!refusal(e) || !isSearch(method, path)) throw e
        proxyRefused = true
      }
    }
    if (!isSearch(method, path)) throw IllegalStateException(DataBundle.message("kibana.error.proxy"))
    return discoverSearch(path, body)
  }

  override fun cancel() = client.cancel()

  /** A search through the search API of Discover. It needs only the Discover privilege. */
  private fun discoverSearch(path: String, body: String?): JsonElement {
    val index = path.trimStart('/').substringBefore("/_search")
    val params = JsonObject().apply {
      addProperty("index", java.net.URLDecoder.decode(index, Charsets.UTF_8))
      add("body", body?.takeIf { it.isNotBlank() }?.let(JsonParser::parseString) ?: JsonObject())
    }
    val response = client.request("POST", "/internal/search/es", JsonObject().apply { add("params", params) }.toString()).asJsonObject
    return response.get("rawResponse") ?: response
  }

  private fun refusal(e: IllegalStateException): Boolean {
    val text = e.message.orEmpty()
    return text.startsWith("HTTP 403") || text.startsWith("HTTP 404") || "not available with the current configuration" in text
  }

  private fun isSearch(method: String, path: String) = (method == "GET" || method == "POST") && path.substringBefore('?').endsWith("/_search")
}

/**
 * The tree of a Kibana connection: the data views, the saved searches and the indices. A data view and a saved search
 * open in the log view. The console takes the requests of the Kibana Dev Tools.
 */
class KibanaSession(val api: KibanaApi, val version: String) : ElasticSession(api) {
  override val logs: LogSource by lazy { KibanaLogs(api, ::indices) }

  override fun children(parent: DataNode?): List<DataNode> = when {
    parent == null -> listOf(
      DataNode(NodeKind.FOLDER, DataBundle.message("kibana.folder.views"), mapOf(FOLDER to VIEWS)),
      DataNode(NodeKind.FOLDER, DataBundle.message("kibana.folder.searches"), mapOf(FOLDER to SEARCHES)),
      DataNode(NodeKind.FOLDER, DataBundle.message("kibana.folder.indices"), mapOf(FOLDER to INDICES)),
    )
    parent.kind == NodeKind.FOLDER && parent.path[FOLDER] == VIEWS -> logs.streams().filter { it.kind == LogStream.Kind.DATA_VIEW }
      .map { DataNode(NodeKind.VIEW, it.title, mapOf(STREAM to it.id), it.pattern.takeIf { pattern -> pattern != it.title }, leaf = true) }
    parent.kind == NodeKind.FOLDER && parent.path[FOLDER] == SEARCHES -> logs.streams().filter { it.kind == LogStream.Kind.SAVED_SEARCH }
      .map { DataNode(NodeKind.VIEW, it.title, mapOf(STREAM to it.id), it.savedQuery.ifEmpty { null }, leaf = true) }
    parent.kind == NodeKind.FOLDER && parent.path[FOLDER] == INDICES -> super.children(null)
    else -> super.children(parent)
  }

  companion object {
    const val FOLDER = "kibanaFolder"
    const val STREAM = "logStream"
    private const val VIEWS = "views"
    private const val SEARCHES = "searches"
    private const val INDICES = "indices"
  }
}

/** The data views and the saved searches of Kibana as log streams, and the Discover page of a search. */
class KibanaLogs(private val api: KibanaApi, indices: () -> List<Pair<String, String>>) : ElasticLogs(api, indices) {
  override fun streams(): List<LogStream> {
    val views = find("index-pattern").map { item ->
      val attributes = item.getAsJsonObject("attributes")
      val pattern = attributes.get("title").asString
      LogStream(item.get("id").asString, attributes.get("name")?.takeIf { !it.isJsonNull && it.asString.isNotEmpty() }?.asString ?: pattern,
                LogStream.Kind.DATA_VIEW, pattern, attributes.get("timeFieldName")?.takeIf { !it.isJsonNull }?.asString.orEmpty())
    }
    val byId = views.associateBy { it.id }
    val searches = find("search").mapNotNull { item -> savedSearch(item, byId) }
    return views.sortedBy { it.title.lowercase() } + searches.sortedBy { it.title.lowercase() }
  }

  /** The filters of a saved search. Only the phrase and the exists filters of Kibana become filters of the view. */
  fun savedFilters(stream: LogStream): List<LogFilter> = filters[stream.id].orEmpty()

  private val filters = java.util.concurrent.ConcurrentHashMap<String, List<LogFilter>>()

  private fun savedSearch(item: JsonObject, views: Map<String, LogStream>): LogStream? {
    val attributes = item.getAsJsonObject("attributes")
    // Kibana 9 keeps the search in the first tab; older versions keep it in the attributes.
    val body = attributes.getAsJsonArray("tabs")?.firstOrNull()?.asJsonObject?.getAsJsonObject("attributes") ?: attributes
    val source = body.getAsJsonObject("kibanaSavedObjectMeta")?.get("searchSourceJSON")?.asString?.let { runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull() }
                 ?: JsonObject()
    val refName = source.get("indexRefName")?.asString
    val viewId = item.getAsJsonArray("references")?.map { it.asJsonObject }?.firstOrNull { refName == null || it.get("name").asString == refName }?.get("id")?.asString
                 ?: source.get("index")?.takeIf { it.isJsonPrimitive }?.asString
    val view = viewId?.let(views::get) ?: return null
    val query = source.getAsJsonObject("query")
    val language = if (query?.get("language")?.asString == "lucene") QueryLanguage.LUCENE else QueryLanguage.KQL
    val id = item.get("id").asString
    filters[id] = source.getAsJsonArray("filter")?.mapNotNull { filter(it.asJsonObject) }.orEmpty()
    return LogStream(id, attributes.get("title").asString, LogStream.Kind.SAVED_SEARCH, view.pattern, view.timeField,
                     query?.get("query")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(), language,
                     body.getAsJsonArray("columns")?.map { it.asString }?.filter { it != "_source" }.orEmpty())
  }

  private fun filter(item: JsonObject): LogFilter? {
    val meta = item.getAsJsonObject("meta") ?: return null
    val negate = meta.get("negate")?.asBoolean == true
    val enabled = meta.get("disabled")?.asBoolean != true
    val key = meta.get("key")?.asString ?: return null
    return when (meta.get("type")?.asString) {
      "phrase" -> meta.getAsJsonObject("params")?.get("query")?.asString?.let { LogFilter(key, it, negate, enabled) }
      "exists" -> LogFilter(key, null, negate, enabled)
      else -> null
    }
  }

  private fun find(type: String): List<JsonObject> {
    val result = ArrayList<JsonObject>()
    var page = 1
    while (true) {
      val response = api.client.request("GET", "/api/saved_objects/_find?type=$type&per_page=1000&page=$page", null).asJsonObject
      val items = response.getAsJsonArray("saved_objects").map { it.asJsonObject }
      result += items
      if (items.isEmpty() || result.size >= response.get("total").asInt) return result
      page++
    }
  }

  override fun browserUrl(query: LogQuery): String {
    val (from, to) = query.resolved
    val time = if (query.range is TimeRange.Relative) "from:now-${TimeRange.shortName(query.range.seconds)},to:now" else "from:'$from',to:'$to'"
    val language = if (query.language == QueryLanguage.LUCENE) "lucene" else "kuery"
    val view = if (query.stream.kind == LogStream.Kind.DATA_VIEW) "dataSource:(dataViewId:'${rison(query.stream.id)}',type:dataView)," else ""
    val saved = if (query.stream.kind == LogStream.Kind.SAVED_SEARCH) "view/${URLEncoder.encode(query.stream.id, Charsets.UTF_8)}" else ""
    val state = "_g=(time:($time))&_a=(${view}query:(language:$language,query:'${rison(query.text)}'))"
    return "${api.client.base}/app/discover#/$saved?" + state.replace(" ", "%20")
  }

  /** A text for a quoted Rison string: `'` and `!` get a `!` before them. */
  private fun rison(text: String) = text.replace("!", "!!").replace("'", "!'")
}
