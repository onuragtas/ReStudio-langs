package dev.restudio.data.graylog

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import dev.restudio.data.elastic.ElasticClient
import java.net.URLEncoder

/** A dashboard of Graylog. */
data class GraylogDashboard(val id: String, val title: String, val description: String)

/**
 * One widget of a dashboard with its result. [columns] and [rows] are empty when the widget has no table, for example
 * a text widget. [error] is the message of Graylog when the widget failed.
 */
data class GraylogWidget(
  val tab: String,
  val title: String,
  val type: String,
  val columns: List<String>,
  val rows: List<List<String?>>,
  val total: Long?,
  val error: String? = null,
)

/**
 * Reads the dashboards of Graylog 5 or later. A dashboard is a view with a saved search. The client runs the saved
 * search, as the web interface does, and turns the result of each widget into a table.
 */
class GraylogDashboards(private val client: ElasticClient) {
  fun list(): List<GraylogDashboard> {
    val page = client.request("GET", "/api/dashboards?per_page=$MAX_DASHBOARDS&sort=title&order=asc", null).asJsonObject
    val items = page.getAsJsonArray("elements") ?: page.getAsJsonArray("views") ?: JsonArray()
    return items.map { it.asJsonObject }.map { GraylogDashboard(it.get("id").asString, it.text("title").orEmpty(), it.text("description").orEmpty()) }
  }

  /** Finds a dashboard by its id or its title. The title match ignores the case. */
  fun find(idOrTitle: String): GraylogDashboard? {
    val all = list()
    return all.firstOrNull { it.id == idOrTitle } ?: all.firstOrNull { it.title.equals(idOrTitle, ignoreCase = true) }
  }

  /**
   * Runs the dashboard [id] and gives its widgets in the order of the tabs and of the positions. With [rangeSeconds],
   * all widgets use the last [rangeSeconds]. Without it, each widget uses its own time range.
   */
  fun run(id: String, rangeSeconds: Long?): List<GraylogWidget> {
    val view = client.request("GET", "/api/views/${path(id)}", null).asJsonObject
    val searchId = view.get("search_id").asString
    val body = JsonObject().apply {
      if (rangeSeconds != null) {
        add("global_override", JsonObject().apply {
          add("timerange", JsonObject().apply {
            addProperty("type", "relative")
            addProperty("range", rangeSeconds)
          })
        })
      }
    }
    var job = client.request("POST", "/api/views/search/${path(searchId)}/execute", body.toString()).asJsonObject
    val deadline = System.currentTimeMillis() + TIMEOUT_MILLIS
    while (job.getAsJsonObject("execution")?.get("done")?.asBoolean != true) {
      check(System.currentTimeMillis() < deadline) { "Graylog did not finish the search of the dashboard in ${TIMEOUT_MILLIS / 1000} seconds." }
      Thread.sleep(POLL_MILLIS)
      job = client.request("GET", "/api/views/search/status/${path(job.get("id").asString)}", null).asJsonObject
    }
    val results = job.getAsJsonObject("results") ?: JsonObject()
    val state = view.getAsJsonObject("state") ?: JsonObject()
    return state.entrySet().flatMap { (queryId, value) -> widgets(value.asJsonObject, results.getAsJsonObject(queryId)) }
  }

  private fun widgets(state: JsonObject, result: JsonObject?): List<GraylogWidget> {
    val titles = state.getAsJsonObject("titles")
    val tab = titles?.getAsJsonObject("tab")?.text("title").orEmpty()
    val names = titles?.getAsJsonObject("widget")
    val mapping = state.getAsJsonObject("widget_mapping") ?: JsonObject()
    val positions = state.getAsJsonObject("positions") ?: JsonObject()
    val searchTypes = result?.getAsJsonObject("search_types") ?: JsonObject()
    val errors = result?.getAsJsonArray("errors")?.map { it.asJsonObject }.orEmpty()
    val widgets = state.getAsJsonArray("widgets")?.map { it.asJsonObject }.orEmpty().sortedWith(compareBy(
      { positions.getAsJsonObject(it.get("id").asString)?.get("row")?.asInt ?: Int.MAX_VALUE },
      { positions.getAsJsonObject(it.get("id").asString)?.get("col")?.asInt ?: Int.MAX_VALUE },
    ))
    return widgets.map { widget ->
      val id = widget.get("id").asString
      val type = widget.text("type").orEmpty()
      val title = names?.text(id) ?: defaultTitle(type)
      val typeIds = mapping.getAsJsonArray(id)?.map { it.asString }.orEmpty()
      val error = errors.firstOrNull { it.text("search_type_id") in typeIds }?.text("description")
      val data = typeIds.firstNotNullOfOrNull { searchTypes.getAsJsonObject(it) }
      when {
        error != null -> GraylogWidget(tab, title, type, emptyList(), emptyList(), null, error)
        data == null -> GraylogWidget(tab, title, type, emptyList(), emptyList(), null)
        data.text("type") == "pivot" -> pivot(tab, title, type, widget.getAsJsonObject("config"), data)
        data.text("type") == "messages" -> messages(tab, title, type, data)
        else -> GraylogWidget(tab, title, type, emptyList(), emptyList(), data.get("total")?.asLong)
      }
    }
  }

  /** One row for each leaf row of the pivot. A column pivot gives one column for each of its values and series. */
  private fun pivot(tab: String, title: String, type: String, config: JsonObject?, data: JsonObject): GraylogWidget {
    val groups = config?.getAsJsonArray("row_pivots")?.flatMap { pivot -> pivot.asJsonObject.getAsJsonArray("fields")?.map { it.asString }.orEmpty() }.orEmpty()
    val leaves = data.getAsJsonArray("rows")?.map { it.asJsonObject }.orEmpty().filter { it.text("source") == "leaf" || groups.isEmpty() }
    val series = LinkedHashSet<String>()
    val values = leaves.map { row ->
      row.getAsJsonArray("values")?.map { it.asJsonObject }.orEmpty().associate { value ->
        val key = value.getAsJsonArray("key").joinToString(" · ") { it.asString }
        series += key
        key to value.get("value")?.takeIf { !it.isJsonNull }?.let(::number)
      }
    }
    val rows = leaves.zip(values).map { (row, cells) ->
      val keys = row.getAsJsonArray("key").map { it.asString }
      keys + List((groups.size - keys.size).coerceAtLeast(0)) { null } + series.map { cells[it] }
    }
    return GraylogWidget(tab, title, type, groups + series, rows.take(MAX_ROWS), data.get("total")?.asLong)
  }

  private fun messages(tab: String, title: String, type: String, data: JsonObject): GraylogWidget {
    val rows = data.getAsJsonArray("messages")?.map { it.asJsonObject.getAsJsonObject("message") }.orEmpty().take(MAX_ROWS).map { message ->
      listOf(message.text("timestamp"), message.text("source"), message.text("message"))
    }
    return GraylogWidget(tab, title, type, listOf("timestamp", "source", "message"), rows, data.get("total_results")?.asLong)
  }

  private fun number(element: JsonElement): String {
    val value = element.asDouble
    return if (value == Math.floor(value) && !value.isInfinite() && kotlin.math.abs(value) < 1e15) value.toLong().toString() else value.toString()
  }

  private fun defaultTitle(type: String) = when (type) {
    "aggregation" -> "Aggregation"
    "messages" -> "Message table"
    else -> type
  }

  companion object {
    private const val MAX_DASHBOARDS = 200
    const val MAX_ROWS = 500
    private const val TIMEOUT_MILLIS = 60_000L
    private const val POLL_MILLIS = 300L

    private fun path(text: String) = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

    private fun JsonObject.text(name: String): String? = get(name)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString
  }
}
