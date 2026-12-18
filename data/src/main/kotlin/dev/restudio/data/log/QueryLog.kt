package dev.restudio.data.log

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import dev.restudio.data.DataBundle
import dev.restudio.data.api.QueryResult
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The log of the data tools in this project, like the Services log of DataGrip: the connects, the queries of the data
 * editors and the consoles, and their results with the time. The "Query Log" tool window shows it. The log is in
 * memory only and keeps the last [MAX_ENTRIES] entries.
 */
@Service(Service.Level.PROJECT)
class QueryLog {
  enum class Kind { INFO, QUERY, RESULT, ERROR }

  /**
   * One line of the log. [source] is the table, the collection or the console that ran the query; an empty source is
   * the connection itself. [millis] is the run time of a result, or null.
   */
  data class Entry(val time: Long, val connectionId: String, val source: String, val kind: Kind, val text: String, val millis: Long? = null)

  /** A table or a console of one connection in the log, with the run time of its last result. */
  data class Source(val connectionId: String, val name: String, val lastMillis: Long?)

  private val entries = ArrayDeque<Entry>()
  private val listeners = CopyOnWriteArrayList<() -> Unit>()

  fun add(entry: Entry) {
    synchronized(entries) {
      entries.addLast(entry)
      while (entries.size > MAX_ENTRIES) entries.removeFirst()
    }
    listeners.forEach { it() }
  }

  /** Logs a connect: a success or the error of a failed attempt. */
  fun connected(connectionId: String, error: Throwable?) {
    val text = if (error == null) DataBundle.message("log.connected")
               else DataBundle.message("log.connect.failed", error.message ?: error.javaClass.simpleName)
    add(Entry(System.currentTimeMillis(), connectionId, "", if (error == null) Kind.INFO else Kind.ERROR, text))
  }

  /** Logs a connection that the server closed. The next call connects again. */
  fun lost(connectionId: String) {
    add(Entry(System.currentTimeMillis(), connectionId, "", Kind.ERROR, DataBundle.message("log.connection.lost")))
  }

  /**
   * Logs one statement of [source] that started at [start] and ran [millis] milliseconds. A table result gives its
   * row count; [firstRow] is the number of its first row, for a page of the data editor.
   */
  fun statement(connectionId: String, source: String, text: String, start: Long, millis: Long, result: QueryResult?, error: String?, firstRow: Long = 1) {
    add(Entry(start, connectionId, source, Kind.QUERY, text.trim()))
    val end = start + millis
    when {
      error != null -> add(Entry(end, connectionId, source, Kind.ERROR, error, millis))
      result is QueryResult.Table -> add(Entry(end, connectionId, source, Kind.RESULT,
                                               DataBundle.message("log.rows", result.rows.size, firstRow, duration(millis)), millis))
      result is QueryResult.Message -> add(Entry(end, connectionId, source, Kind.RESULT, DataBundle.message("log.message", result.text, duration(millis)), millis))
      else -> add(Entry(end, connectionId, source, Kind.RESULT, DataBundle.message("log.done", duration(millis)), millis))
    }
  }

  /** The entries of [connectionId] and [source], the oldest first. A null filter takes all. */
  fun entries(connectionId: String? = null, source: String? = null): List<Entry> = synchronized(entries) {
    entries.filter { (connectionId == null || it.connectionId == connectionId) && (source == null || it.source == source) }
  }

  /** The sources of each connection, in the order of their first entry. */
  fun sources(): Map<String, List<Source>> {
    val result = LinkedHashMap<String, LinkedHashMap<String, Source>>()
    for (entry in entries()) {
      val sources = result.getOrPut(entry.connectionId) { LinkedHashMap() }
      if (entry.source.isEmpty()) continue
      val old = sources[entry.source]
      sources[entry.source] = Source(entry.connectionId, entry.source, entry.millis ?: old?.lastMillis)
    }
    return result.mapValues { it.value.values.toList() }
  }

  fun clear() {
    synchronized(entries) { entries.clear() }
    listeners.forEach { it() }
  }

  /** Calls [listener] after each change, on the thread of the change, until [parent] is disposed. */
  fun addListener(parent: Disposable, listener: () -> Unit) {
    listeners += listener
    Disposer.register(parent) { listeners -= listener }
  }

  companion object {
    const val MAX_ENTRIES = 5000

    fun getInstance(project: Project): QueryLog = project.service()

    /** A run time like DataGrip: "475 ms", "1 s 796 ms", "2 m 5 s". */
    fun duration(millis: Long): String = when {
      millis < 1000 -> "$millis ms"
      millis < 60_000 -> "${millis / 1000} s ${millis % 1000} ms"
      else -> "${millis / 60_000} m ${millis % 60_000 / 1000} s"
    }

    /** The time of an entry in the log, with the milliseconds. */
    fun time(millis: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format(Date(millis))
  }
}
