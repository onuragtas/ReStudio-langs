package dev.restudio.data.logs

/**
 * Groups log messages by their pattern, like the log patterns of Kibana. The pattern of a message replaces the
 * variable parts with `<*>`: numbers, ids, times, addresses and quoted values. Then "order 1001 done" and "order 1002
 * done" have the same pattern "order <*> done".
 */
object LogPatterns {
  data class Pattern(val text: String, val count: Int, val sample: LogRecord, val words: List<String>)

  private val VARIABLES = listOf(
    Regex("""\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b"""),
    Regex("""\b\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}(:\d{2}(\.\d+)?)?(Z|[+-]\d{2}:?\d{2})?\b"""),
    Regex("""\b\d{1,3}(\.\d{1,3}){3}(:\d+)?\b"""),
    Regex("""\b[a-z][a-z0-9+.-]*://\S+"""),
    Regex(""""[^"]*"|'[^']*'"""),
    Regex("""\b(?=[0-9a-fA-F]*\d)[0-9a-fA-F]{12,}\b"""),
    Regex("""\b[\w.+-]+@[\w-]+\.[\w.-]+\b"""),
    Regex("""(?<=[=:])[^\s,;)\]}]+"""),
    Regex("""\b\d+(\.\d+)?(ms|s|m|h|kb|mb|gb|b|%)?\b""", RegexOption.IGNORE_CASE),
    Regex("""\b(?=\w*\d)\w*[-_]\w+\b"""),
  )
  private val STARS = Regex("""<\*>(\s*<\*>)+""")

  /** The pattern of one message. Only the first line counts, so a stack trace does not split a group. */
  fun of(message: String): String {
    var text = message.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty().take(MAX_LENGTH)
    for (variable in VARIABLES) text = variable.replace(text, "<*>")
    return STARS.replace(text, "<*>")
  }

  /** The patterns of the [messageField] values of [records], the largest group first. */
  fun group(records: List<LogRecord>, messageField: String): List<Pattern> {
    val groups = LinkedHashMap<String, MutableList<LogRecord>>()
    for (record in records) {
      val message = record.text(messageField) ?: continue
      groups.getOrPut(of(message)) { ArrayList() } += record
    }
    return groups.map { (text, members) -> Pattern(text, members.size, members.first(), words(text)) }.sortedByDescending { it.count }
  }

  /** The constant words of [pattern] that a search can use. */
  fun words(pattern: String): List<String> =
    pattern.split(Regex("""<\*>|[^\p{L}\p{N}_]+""")).filter { it.length >= 3 && it.any(Char::isLetter) }.distinct()

  /** A query that finds the messages of [pattern]: its constant words as phrases with AND. */
  fun query(pattern: Pattern, field: String): String =
    pattern.words.take(MAX_WORDS).joinToString(" AND ") { "$field:\"$it\"" }

  private const val MAX_LENGTH = 500
  private const val MAX_WORDS = 6
}
