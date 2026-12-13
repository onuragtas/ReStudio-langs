package dev.restudio.data.elastic

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.QueryResult
import java.net.URLEncoder

/**
 * The documents and the settings of one index for the index editor: query DSL search with pages, the documents as
 * JSON, the mapping, the settings and the aliases. All calls block; do not call them on the EDT.
 */
class ElasticIndexData(session: DataSession, val index: String) {
  private val elastic = session as? ElasticSession ?: error(DataBundle.message("elastic.error.session"))
  private val client get() = elastic.client
  private val path get() = "/" + encode(index)

  /** One page of hits. [sources] has the `_source` of each row of [table], in the same order. */
  data class Page(val table: QueryResult.Table, val ids: List<String>, val sources: List<JsonObject>, val total: Long?)

  /**
   * Searches with [query], one query DSL object. It is either the query clause, like `{"term": {"a": 1}}`, or a full
   * search body with a `query` key. An empty text matches all documents. [sort] is the JSON of the `sort` key, or empty.
   */
  fun search(query: String, sort: String, from: Int, size: Int): Page {
    val start = System.nanoTime()
    val body = searchBody(query, sort, from, size)
    val json = client.request("POST", "$path/_search", body.toString())
    val millis = (System.nanoTime() - start) / 1_000_000
    val table = elastic.toResult(json, millis) as QueryResult.Table
    val hitsObject = json.asJsonObject.getAsJsonObject("hits")
    val hits = hitsObject.getAsJsonArray("hits").map { it.asJsonObject }
    val total = hitsObject.get("total")?.let { if (it is JsonObject) it.get("value")?.asLong else it.asLong }
    return Page(table, hits.map { it.get("_id").asString }, hits.map { it.getAsJsonObject("_source") ?: JsonObject() }, total)
  }

  /** The `_source` of the document [id] as pretty JSON. */
  fun document(id: String): String = PRETTY.toJson(client.request("GET", "$path/_doc/${encode(id)}", null).asJsonObject.get("_source"))

  /** Writes the document [json]. A null or empty [id] lets the server make one. Gives the `_id` of the document. */
  fun save(id: String?, json: String): String {
    val source = parseObject(json)
    val reply = if (id.isNullOrBlank()) client.request("POST", "$path/_doc?refresh=true", source.toString())
    else client.request("PUT", "$path/_doc/${encode(id)}?refresh=true", source.toString())
    return reply.asJsonObject.get("_id").asString
  }

  /** Deletes the documents [ids] in one bulk request. */
  fun delete(ids: List<String>) {
    if (ids.isEmpty()) return
    val lines = ids.joinToString("\n", postfix = "\n") { id ->
      JsonObject().apply { add("delete", JsonObject().apply { addProperty("_index", index); addProperty("_id", id) }) }.toString()
    }
    val reply = client.request("POST", "/_bulk?refresh=true", lines).asJsonObject
    if (reply.get("errors")?.asBoolean == true) error(DataBundle.message("elastic.error.bulk", COMPACT.toJson(reply.getAsJsonArray("items").first())))
  }

  /** The mapping of the index as pretty JSON. */
  fun mapping(): String = PRETTY.toJson(first(client.request("GET", "$path/_mapping", null)).get("mappings"))

  /** Adds fields to the mapping. Elasticsearch cannot change the type of a field that exists. */
  fun putMapping(json: String) {
    client.request("PUT", "$path/_mapping", parseObject(json).toString())
  }

  /** The settings of the index as pretty JSON. */
  fun settings(): String = PRETTY.toJson(first(client.request("GET", "$path/_settings", null)).get("settings"))

  /** Changes the dynamic settings, for example `{"index": {"number_of_replicas": 0}}`. */
  fun putSettings(json: String) {
    client.request("PUT", "$path/_settings", parseObject(json).toString())
  }

  fun aliases(): List<String> = first(client.request("GET", "$path/_alias", null)).getAsJsonObject("aliases")?.keySet()?.sorted().orEmpty()

  fun addAlias(alias: String) = aliasAction("add", alias)

  fun removeAlias(alias: String) = aliasAction("remove", alias)

  private fun aliasAction(action: String, alias: String) {
    val body = JsonObject().apply {
      add("actions", JsonArray().apply {
        add(JsonObject().apply { add(action, JsonObject().apply { addProperty("index", index); addProperty("alias", alias.trim()) }) })
      })
    }
    client.request("POST", "/_aliases", body.toString())
  }

  /** The object of the first index in a reply like `{"orders": {...}}`. */
  private fun first(reply: JsonElement): JsonObject = reply.asJsonObject.entrySet().first().value.asJsonObject

  companion object {
    private val PRETTY = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()
    private val COMPACT = GsonBuilder().disableHtmlEscaping().create()

    /** The search body for [ElasticIndexData.search]. */
    fun searchBody(query: String, sort: String, from: Int, size: Int): JsonObject {
      val body = JsonObject()
      val parsed = if (query.isBlank()) null else parseObject(query)
      if (parsed != null && parsed.has("query")) parsed.entrySet().forEach { (key, value) -> body.add(key, value) }
      else body.add("query", parsed ?: JsonObject().apply { add("match_all", JsonObject()) })
      if (sort.isNotBlank()) body.add("sort", JsonParser.parseString(sort))
      body.addProperty("from", from)
      body.addProperty("size", size)
      body.addProperty("track_total_hits", true)
      return body
    }

    /** The body of a new index from the settings and the mappings JSON. An empty text leaves its part out. */
    fun createBody(settings: String, mappings: String): String {
      val body = JsonObject()
      if (settings.isNotBlank()) body.add("settings", parseObject(settings))
      if (mappings.isNotBlank()) body.add("mappings", parseObject(mappings))
      return body.toString()
    }

    fun createIndex(session: DataSession, name: String, body: String) {
      val elastic = session as? ElasticSession ?: error(DataBundle.message("elastic.error.session"))
      elastic.client.request("PUT", "/" + encode(name.trim()), body.ifBlank { null })
    }

    fun deleteIndex(session: DataSession, name: String) {
      val elastic = session as? ElasticSession ?: error(DataBundle.message("elastic.error.session"))
      elastic.client.request("DELETE", "/" + encode(name), null)
    }

    /** The aliases of all indices, as pairs of an alias and its index. */
    fun allAliases(session: DataSession): List<Pair<String, String>> {
      val elastic = session as? ElasticSession ?: error(DataBundle.message("elastic.error.session"))
      return elastic.client.request("GET", "/_alias", null).asJsonObject.entrySet().flatMap { (index, value) ->
        value.asJsonObject.getAsJsonObject("aliases")?.keySet().orEmpty().map { it to index }
      }.sortedWith(compareBy({ it.first }, { it.second }))
    }

    /** Parses a JSON object, or throws an error that names the problem. */
    fun parseObject(text: String): JsonObject {
      val element = try {
        JsonParser.parseString(text)
      }
      catch (e: Exception) {
        throw IllegalArgumentException(DataBundle.message("elastic.error.json", e.cause?.message ?: e.message.orEmpty()))
      }
      require(element is JsonObject) { DataBundle.message("elastic.error.json", (element as? JsonPrimitive)?.toString() ?: element.toString().take(40)) }
      return element
    }

    private fun encode(text: String) = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")
  }
}
