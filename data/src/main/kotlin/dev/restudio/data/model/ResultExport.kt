package dev.restudio.data.model

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import dev.restudio.data.api.QueryResult
import java.nio.file.Files
import java.nio.file.Path

/** Writes a result table as CSV (RFC 4180) or as a JSON array of objects. A null cell is empty in CSV and `null` in JSON. */
object ResultExport {
  fun csv(table: QueryResult.Table): String = buildString {
    append(table.columns.joinToString(",") { csvCell(it) }).append("\r\n")
    for (row in table.rows) append(row.joinToString(",") { csvCell(it) }).append("\r\n")
  }

  fun json(table: QueryResult.Table): String = buildString {
    append("[\n")
    table.rows.forEachIndexed { index, row ->
      append("  {")
      table.columns.forEachIndexed { i, column ->
        if (i > 0) append(", ")
        append(jsonString(column)).append(": ").append(row.getOrNull(i)?.let(::jsonString) ?: "null")
      }
      append(if (index < table.rows.size - 1) "},\n" else "}\n")
    }
    append("]\n")
  }

  private fun csvCell(value: String?): String {
    if (value == null) return ""
    return if (value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + value.replace("\"", "\"\"") + "\"" else value
  }

  private fun jsonString(value: String): String = buildString {
    append('"')
    for (c in value) {
      when {
        c == '"' -> append("\\\"")
        c == '\\' -> append("\\\\")
        c == '\n' -> append("\\n")
        c == '\r' -> append("\\r")
        c == '\t' -> append("\\t")
        c < ' ' -> append("\\u%04x".format(c.code))
        else -> append(c)
      }
    }
    append('"')
  }
}

/**
 * Keeps the console text of each connection in the IDE config folder, so the text is there again after a restart.
 *
 * The file name is the connection id, so a rename of the connection keeps its console.
 */
object ConsoleStore {
  private val LOG = logger<ConsoleStore>()

  private fun file(connectionId: String, extension: String): Path =
    PathManager.getConfigDir().resolve("restudio-data").resolve("consoles").resolve("$connectionId.$extension")

  fun load(connectionId: String, extension: String): String =
    runCatching { Files.readString(file(connectionId, extension)) }.getOrDefault("")

  fun save(connectionId: String, extension: String, text: String) {
    try {
      val path = file(connectionId, extension)
      Files.createDirectories(path.parent)
      Files.writeString(path, text)
    }
    catch (e: Exception) {
      LOG.warn("Cannot save the console of $connectionId", e)
    }
  }

  fun delete(connectionId: String) {
    for (extension in listOf("sql", "redis", "js")) runCatching { Files.deleteIfExists(file(connectionId, extension)) }
  }
}
