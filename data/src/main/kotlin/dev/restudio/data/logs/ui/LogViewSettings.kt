package dev.restudio.data.logs.ui

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.util.xmlb.annotations.MapAnnotation
import com.intellij.util.xmlb.annotations.XCollection
import dev.restudio.data.logs.LogFilter
import dev.restudio.data.logs.QueryLanguage

/** How a column shows its values. */
enum class ColumnFormat {
  /** Time fields as time, numbers to the right, objects as compact JSON. */
  AUTO,
  TEXT,
  /** JSON with indents, in the detail and in the tooltip. One line in the cell. */
  JSON,
  NUMBER,
  /** The time in the local time zone. */
  TIME_LOCAL,
  TIME_UTC,
  /** The time as "5 min ago". */
  TIME_RELATIVE,
  /** The level as a colored badge. */
  LEVEL,
}

/** One column of the log table. [width] is in unscaled pixels; 0 means the default. */
data class LogColumn(val field: String, val width: Int = 0, val format: ColumnFormat = ColumnFormat.AUTO, val pinned: Boolean = false)

/** The density of the table rows. */
enum class Density { COMPACT, NORMAL, SPACIOUS }

/**
 * The layout of the log view of one stream: the columns, the row look and the last search. The view saves it on each
 * change, so the next open of the stream looks the same.
 */
data class LogLayout(
  val columns: List<LogColumn> = emptyList(),
  /** Long text wraps in the row. Without it, the cell shows one line. */
  val wrap: Boolean = false,
  val density: Density = Density.COMPACT,
  /** The rows get the color of their level. */
  val levelColors: Boolean = true,
  /** The field of the level. Empty means that the view finds it. */
  val levelField: String = "",
  val language: QueryLanguage? = null,
  val query: String = "",
  val filters: List<LogFilter> = emptyList(),
  val rangeSeconds: Long = 15 * 60,
  val histogram: Boolean = true,
  val fieldList: Boolean = true,
  val detail: Boolean = true,
  /** The maximum length of a cell text before "…". 0 means no limit. */
  val maxCellText: Int = 300,
)

/** A named search with its layout. The user opens it again from the Views menu of any stream of the same connection. */
data class LogSavedView(val name: String, val connectionId: String, val streamId: String, val layout: LogLayout)

/**
 * The layouts, the saved views and the query history of the log views. They are application-wide, like the
 * connections. Each value is a JSON text, so a new field of a later version gets its default.
 */
@Service(Service.Level.APP)
@State(name = "ReStudioDataLogs", storages = [Storage("restudio-data-logs.xml")])
class LogViewSettings : PersistentStateComponent<LogViewSettings.State> {
  class State {
    @MapAnnotation
    var layouts: MutableMap<String, String> = LinkedHashMap()

    @XCollection
    var views: MutableList<String> = mutableListOf()

    @MapAnnotation
    var history: MutableMap<String, String> = LinkedHashMap()
  }

  private var state = State()

  override fun getState(): State = state

  override fun loadState(state: State) {
    this.state = state
  }

  fun layout(connectionId: String, streamId: String): LogLayout? = state.layouts[key(connectionId, streamId)]?.let(::decodeLayout)

  fun saveLayout(connectionId: String, streamId: String, layout: LogLayout) {
    state.layouts[key(connectionId, streamId)] = GSON.toJson(layout)
  }

  /** The saved views of [connectionId], by name. */
  fun views(connectionId: String): List<LogSavedView> = state.views.mapNotNull(::decodeView).filter { it.connectionId == connectionId }.sortedBy { it.name.lowercase() }

  /** Adds [view], or replaces the view with the same name in the same connection. */
  fun saveView(view: LogSavedView) {
    state.views.removeIf { decodeView(it)?.let { old -> old.name == view.name && old.connectionId == view.connectionId } == true }
    state.views.add(GSON.toJson(view))
  }

  fun removeView(connectionId: String, name: String) {
    state.views.removeIf { decodeView(it)?.let { old -> old.name == name && old.connectionId == connectionId } == true }
  }

  /** The saved views of [connectionId] as JSON, for the export. */
  fun exportViews(connectionId: String): String = PRETTY.toJson(views(connectionId).map { it.copy(connectionId = "") })

  /** Reads the views of an export into [connectionId]. Gives the number of views. */
  fun importViews(connectionId: String, json: String): Int {
    val list = JsonParser.parseString(json).asJsonArray.mapNotNull { decodeView(it.toString()) }
    list.forEach { saveView(it.copy(connectionId = connectionId)) }
    return list.size
  }

  /** The last queries of [connectionId], the newest first. */
  fun history(connectionId: String): List<String> =
    state.history[connectionId]?.let { runCatching { GSON.fromJson<List<String>>(it, STRINGS) }.getOrNull() }.orEmpty()

  fun addHistory(connectionId: String, query: String) {
    if (query.isBlank()) return
    val list = (listOf(query.trim()) + history(connectionId).filter { it != query.trim() }).take(MAX_HISTORY)
    state.history[connectionId] = GSON.toJson(list)
  }

  companion object {
    private const val MAX_HISTORY = 50
    private val GSON = GsonBuilder().create()
    private val PRETTY = GsonBuilder().setPrettyPrinting().create()
    private val STRINGS = object : TypeToken<List<String>>() {}.type

    fun getInstance(): LogViewSettings = service()

    private fun key(connectionId: String, streamId: String) = "$connectionId/$streamId"

    /**
     * Gson does not use the defaults of a Kotlin class, so the fields of the text go over the fields of a default
     * layout. A layout of an older version then gets the new defaults.
     */
    fun decodeLayout(json: String): LogLayout? = runCatching {
      val defaults = GSON.toJsonTree(LogLayout()).asJsonObject
      JsonParser.parseString(json).asJsonObject.entrySet().forEach { (key, value) -> defaults.add(key, value) }
      val layout = GSON.fromJson(defaults, LogLayout::class.java)
      // Gson leaves a missing enum null, although the Kotlin type says that it is not.
      layout.copy(columns = layout.columns.map { column -> column.copy(format = orDefault(column.format, ColumnFormat.AUTO)) })
    }.getOrNull()

    private fun <T> orDefault(value: T?, default: T): T = value ?: default

    private fun decodeView(json: String): LogSavedView? = runCatching {
      val item = JsonParser.parseString(json).asJsonObject
      LogSavedView(item.get("name").asString, item.get("connectionId")?.asString.orEmpty(), item.get("streamId")?.asString.orEmpty(),
                   decodeLayout(item.getAsJsonObject("layout").toString()) ?: LogLayout())
    }.getOrNull()
  }
}
