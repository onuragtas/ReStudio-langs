package dev.restudio.data.ai.agent

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDate

/**
 * The usage of the agent on each day, for all chats of all projects. A deleted chat stays in it, because its cost was
 * spent. The file is small: one entry for each day.
 */
class AgentLedger(private val file: Path) {
  private val lock = Any()

  /** Adds [delta] to the usage of [day]. A delta without calls changes nothing. */
  fun add(delta: AgentUsageTotals, day: LocalDate = LocalDate.now()) {
    if (delta.requests <= 0) return
    synchronized(lock) {
      val days = read()
      days[day] = (days[day] ?: AgentUsageTotals()).add(delta)
      write(days)
    }
  }

  fun day(day: LocalDate = LocalDate.now()): AgentUsageTotals = synchronized(lock) { read()[day] ?: AgentUsageTotals() }

  /** The usage of the month of [day]. */
  fun month(day: LocalDate = LocalDate.now()): AgentUsageTotals = synchronized(lock) {
    read().filterKeys { it.year == day.year && it.month == day.month }.values.fold(AgentUsageTotals()) { sum, item -> sum.add(item) }
  }

  fun total(): AgentUsageTotals = synchronized(lock) { read().values.fold(AgentUsageTotals()) { sum, item -> sum.add(item) } }

  private fun read(): MutableMap<LocalDate, AgentUsageTotals> {
    if (!Files.isRegularFile(file)) return sortedMapOf()
    val json = runCatching { JsonParser.parseString(Files.readString(file)).asJsonObject }.getOrNull() ?: return sortedMapOf()
    val days = json.getAsJsonObject("days") ?: return sortedMapOf()
    return days.entrySet().mapNotNull { (key, value) ->
      val day = runCatching { LocalDate.parse(key) }.getOrNull() ?: return@mapNotNull null
      day to AgentUsageTotals.fromJson(value.takeIf { it.isJsonObject }?.asJsonObject)
    }.toMap(sortedMapOf())
  }

  private fun write(days: Map<LocalDate, AgentUsageTotals>) {
    Files.createDirectories(file.parent)
    val json = JsonObject().apply {
      addProperty("version", 1)
      add("days", JsonObject().apply { days.forEach { (day, totals) -> add(day.toString(), totals.toJson()) } })
    }
    val temporary = Files.createTempFile(file.parent, file.fileName.toString(), ".tmp")
    Files.writeString(temporary, GSON.toJson(json))
    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
  }

  private companion object {
    val GSON = GsonBuilder().setPrettyPrinting().create()
  }
}

/** A file that the agent changed in a chat: the lines that it added and removed, and true when it made the file. */
data class AgentFileChange(val path: String, val added: Int, val removed: Int, val created: Boolean) {
  companion object {
    /** Compares the text before the first change of the chat with the text now. A null [before] is a new file. */
    fun of(path: String, before: String?, after: String?): AgentFileChange {
      val old = before?.let(::lines) ?: emptyArray()
      val new = after?.let(::lines) ?: emptyArray()
      var added = 0
      var removed = 0
      val change = runCatching { com.intellij.util.diff.Diff.buildChanges(old, new) }.getOrNull()
      if (change == null && (old.isNotEmpty() || new.isNotEmpty()) && !old.contentEquals(new)) {
        // The texts are too large for the diff: count all lines.
        added = new.size
        removed = old.size
      }
      var item = change
      while (item != null) {
        added += item.inserted
        removed += item.deleted
        item = item.link
      }
      return AgentFileChange(path, added, removed, before == null)
    }

    private fun lines(text: String): Array<String> = if (text.isEmpty()) emptyArray() else text.replace("\r\n", "\n").removeSuffix("\n").split('\n').toTypedArray()
  }
}
