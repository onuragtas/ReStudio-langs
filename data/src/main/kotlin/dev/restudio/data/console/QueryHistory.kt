package dev.restudio.data.console

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import java.nio.file.Files
import java.nio.file.Path

/**
 * The statements that the consoles of each connection ran, the newest first. The history is in the IDE config folder,
 * so it is there again after a restart. Each connection keeps up to [MAX_ENTRIES] statements.
 */
object QueryHistory {
  /** One run of a statement. [time] is the start in milliseconds since 1970. [error] is null when the run worked. */
  data class Entry(val text: String, val time: Long, val millis: Long, val error: String? = null)

  const val MAX_ENTRIES = 1000

  private val LOG = logger<QueryHistory>()
  private val gson = Gson()
  private val cache = HashMap<String, MutableList<Entry>>()

  /** The folder of the history files. The tests change it. */
  @Volatile
  var folder: Path = PathManager.getConfigDir().resolve("restudio-data").resolve("history")

  private fun file(connectionId: String): Path = folder.resolve("$connectionId.json")

  /** The entries of [connectionId], the newest first. */
  @Synchronized
  fun entries(connectionId: String): List<Entry> = load(connectionId).toList()

  /**
   * The entries whose text has each word of [query], in any order and case. The newest come first. An empty query gives
   * all entries.
   */
  fun search(connectionId: String, query: String): List<Entry> {
    val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return entries(connectionId).filter { entry -> words.all { entry.text.lowercase().contains(it) } }
  }

  /** Adds a run. A run of the same text as the newest entry replaces that entry. */
  @Synchronized
  fun add(connectionId: String, entry: Entry) {
    if (entry.text.isBlank()) return
    val list = load(connectionId)
    if (list.firstOrNull()?.text == entry.text) list.removeAt(0)
    list.add(0, entry)
    while (list.size > MAX_ENTRIES) list.removeAt(list.size - 1)
    save(connectionId, list)
  }

  @Synchronized
  fun clear(connectionId: String) {
    cache.remove(connectionId)
    runCatching { Files.deleteIfExists(file(connectionId)) }
  }

  private fun load(connectionId: String): MutableList<Entry> = cache.getOrPut(connectionId) {
    try {
      val path = file(connectionId)
      if (!Files.exists(path)) mutableListOf()
      else gson.fromJson<List<Entry>>(Files.readString(path), object : TypeToken<List<Entry>>() {}.type).orEmpty().toMutableList()
    }
    catch (e: Exception) {
      LOG.warn("Cannot read the query history of $connectionId", e)
      mutableListOf()
    }
  }

  private fun save(connectionId: String, list: List<Entry>) {
    try {
      val path = file(connectionId)
      Files.createDirectories(path.parent)
      Files.writeString(path, gson.toJson(list))
    }
    catch (e: Exception) {
      LOG.warn("Cannot save the query history of $connectionId", e)
    }
  }
}
