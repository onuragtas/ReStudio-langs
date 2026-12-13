package dev.restudio.data.model

import dev.restudio.data.DataBundle

/**
 * Finds the console statements that can remove much data at once: `DELETE` and `UPDATE` without `WHERE`, `DROP`,
 * `TRUNCATE`, `ALTER ... DROP`, the Redis `FLUSHALL` and `FLUSHDB`, and the MongoDB `drop`. The console asks before it
 * runs them, on each connection.
 */
object DangerousStatements {
  /** One text for each dangerous statement of [text] in a console with the file [extension]. Empty when all are safe. */
  fun find(extension: String, text: String): List<String> = when (extension) {
    "sql" -> StatementSplitter.split(text).mapNotNull { sql(it.substring(text)) }
    "redis" -> text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.mapNotNull { line ->
      val command = line.substringBefore(' ').uppercase()
      if (command == "FLUSHALL" || command == "FLUSHDB") DataBundle.message("danger.flush", command) else null
    }
    "js" -> MONGO_DROP.findAll(text).map { DataBundle.message("danger.drop", short(it.value)) }.toList()
    else -> emptyList()
  }

  /** The reason of one SQL statement, or null when it is safe. */
  private fun sql(statement: String): String? {
    // The words in strings, quoted names and comments are not commands.
    val clean = statement
      .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), " ")
      .replace(Regex("""--[^\n]*"""), " ")
      .replace(Regex("""'(?:[^']|'')*'|"(?:[^"]|"")*"|`[^`]*`"""), "x")
    val words = WORD.findAll(clean).map { it.value.uppercase() }.toList()
    val first = words.firstOrNull() ?: return null
    val text = short(statement)
    return when {
      first == "DELETE" && "WHERE" !in words -> DataBundle.message("danger.delete", text)
      first == "UPDATE" && "WHERE" !in words -> DataBundle.message("danger.update", text)
      first == "DROP" -> DataBundle.message("danger.drop", text)
      first == "TRUNCATE" -> DataBundle.message("danger.truncate", text)
      first == "ALTER" && "DROP" in words -> DataBundle.message("danger.drop", text)
      else -> null
    }
  }

  private fun short(text: String): String {
    val line = text.trim().replace(Regex("\\s+"), " ")
    return if (line.length > MAX_TEXT) line.take(MAX_TEXT - 1) + "…" else line
  }

  private const val MAX_TEXT = 80
  private val WORD = Regex("""[A-Za-z_]+""")
  private val MONGO_DROP = Regex("""[\w.]*\.(drop|dropDatabase)\s*\(\s*\)""")
}
