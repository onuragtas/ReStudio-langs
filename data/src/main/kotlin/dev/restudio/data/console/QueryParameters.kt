package dev.restudio.data.console

import dev.restudio.data.model.StatementSplitter

/**
 * Finds the parameters of a SQL text: `:name`, `?` and `${name}`.
 *
 * The search skips strings, quoted names and comments. A `::` cast of PostgreSQL and a `:=` of MySQL are not
 * parameters. A `?` is a parameter only after an operator, a comma, a parenthesis or a keyword such as `LIMIT`. Thus
 * the JSON operator `data ? 'key'` of PostgreSQL is not a parameter.
 */
object QueryParameters {
  enum class Kind {
    /** `:name`. Its value is a literal, which the console quotes when necessary. */
    NAMED,

    /** `?`. Its key is `?1`, `?2` and so on, in the order of the text. */
    POSITIONAL,

    /** `${name}`. Its value goes into the text as it is. */
    VARIABLE,
  }

  /** One parameter. [start] and [end] are the offsets of its text, [end] exclusive. */
  data class Parameter(val key: String, val kind: Kind, val start: Int, val end: Int)

  /** The parameters of [text]. The first `?` gets the key `?`[firstPosition]. */
  fun find(text: String, firstPosition: Int = 1): List<Parameter> {
    val result = mutableListOf<Parameter>()
    var position = firstPosition
    var i = 0
    while (i < text.length) {
      val c = text[i]
      when {
        c == '\'' || c == '"' || c == '`' -> i = skipQuoted(text, i, c)
        c == '-' && text.startsWith("--", i) -> i = lineEnd(text, i)
        c == '/' && text.startsWith("/*", i) -> i = text.indexOf("*/", i + 2).let { if (it < 0) text.length else it + 2 }
        c == '$' && text.startsWith("\${", i) -> {
          val close = text.indexOf('}', i + 2)
          val name = if (close < 0) "" else text.substring(i + 2, close).trim()
          if (NAME.matches(name)) {
            result += Parameter(name, Kind.VARIABLE, i, close + 1)
            i = close + 1
          }
          else i++
        }
        c == '$' -> i = skipDollarQuoted(text, i)
        c == ':' && text.getOrNull(i + 1)?.let { it.isLetter() || it == '_' } == true && text.getOrNull(i - 1) != ':' &&
        text.getOrNull(i - 1)?.let { it.isLetterOrDigit() || it == '_' } != true -> {
          var end = i + 1
          while (end < text.length && (text[end].isLetterOrDigit() || text[end] == '_')) end++
          result += Parameter(text.substring(i + 1, end), Kind.NAMED, i, end)
          i = end
        }
        c == '?' && isPositional(text, i) -> {
          result += Parameter("?${position++}", Kind.POSITIONAL, i, i + 1)
          i++
        }
        else -> i++
      }
    }
    return result
  }

  /** Puts the values into [text]. [values] maps a [Parameter.key] to its SQL text. A parameter without a value stays. */
  fun substitute(text: String, parameters: List<Parameter>, values: Map<String, String>): String {
    val result = StringBuilder(text)
    for (parameter in parameters.sortedByDescending { it.start }) {
      val value = values[parameter.key] ?: continue
      result.replace(parameter.start, parameter.end, value)
    }
    return result.toString()
  }

  /**
   * The SQL text of a value that the user typed. A number, `NULL`, `TRUE`, `FALSE` and a text in single quotes stay as
   * they are. Another text gets single quotes.
   */
  fun literal(value: String): String {
    val trimmed = value.trim()
    return when {
      NUMBER.matches(trimmed) -> trimmed
      trimmed.uppercase() in setOf("NULL", "TRUE", "FALSE") -> trimmed
      trimmed.length >= 2 && trimmed.startsWith("'") && trimmed.endsWith("'") -> trimmed
      else -> "'" + value.replace("'", "''") + "'"
    }
  }

  private fun isPositional(text: String, at: Int): Boolean {
    val next = text.getOrNull(at + 1)
    if (next == '|' || next == '&' || next == '?') return false
    var i = at - 1
    while (i >= 0 && text[i].isWhitespace()) i--
    if (i < 0) return false
    val before = text[i]
    if (before in "=<>(,+-*/[") return true
    if (!before.isLetter()) return false
    var start = i
    while (start > 0 && text[start - 1].isLetter()) start--
    return text.substring(start, i + 1).uppercase() in KEYWORDS_BEFORE_VALUE
  }

  private val KEYWORDS_BEFORE_VALUE = setOf(
    "LIMIT", "OFFSET", "AND", "OR", "NOT", "BETWEEN", "LIKE", "ILIKE", "IN", "IS", "THEN", "ELSE", "WHEN", "SELECT", "VALUES",
    "SET", "RETURN", "TOP", "FETCH", "FIRST", "NEXT", "BY", "CASE",
  )
  private val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
  private val NUMBER = Regex("""[+-]?(\d+(\.\d*)?|\.\d+)([eE][+-]?\d+)?""")

  private fun skipQuoted(text: String, from: Int, quote: Char): Int {
    var i = from + 1
    while (i < text.length) {
      if (text[i] == quote) {
        if (i + 1 < text.length && text[i + 1] == quote) i += 2 else return i + 1
      }
      else if (text[i] == '\\' && quote == '\'') i += 2
      else i++
    }
    return text.length
  }

  private fun lineEnd(text: String, from: Int): Int = text.indexOf('\n', from).let { if (it < 0) text.length else it + 1 }

  private fun skipDollarQuoted(text: String, from: Int): Int {
    val tagEnd = text.indexOf('$', from + 1)
    if (tagEnd < 0) return from + 1
    val tag = text.substring(from, tagEnd + 1)
    if (!tag.drop(1).dropLast(1).all { it.isLetterOrDigit() || it == '_' } || tag.getOrNull(1)?.isDigit() == true) return from + 1
    val close = text.indexOf(tag, tagEnd + 1)
    return if (close < 0) text.length else close + tag.length
  }
}

/** One part of a SQL script. */
sealed interface ScriptItem {
  /** A SQL statement. [text] can still have parameters and variables. */
  data class Statement(val text: String) : ScriptItem

  /** `@set name = value`. The value is SQL text. */
  data class SetVariable(val name: String, val value: String) : ScriptItem

  /** `@include path`. The path is relative to the folder of the script, or absolute. */
  data class Include(val path: String) : ScriptItem
}

/**
 * Splits a SQL script into statements and script commands. A script command is a line that starts with `@set` or
 * `@include`. It ends at the end of its line, and it also ends the statement before it.
 */
object ScriptParser {
  fun parse(text: String): List<ScriptItem> {
    val items = mutableListOf<ScriptItem>()
    val buffer = StringBuilder()
    fun flush() {
      val chunk = buffer.toString()
      StatementSplitter.split(chunk).forEach { items += ScriptItem.Statement(it.substring(chunk)) }
      buffer.clear()
    }
    for (line in text.lines()) {
      val command = command(line)
      if (command == null) {
        buffer.append(line).append('\n')
        continue
      }
      flush()
      items += command
    }
    flush()
    return items
  }

  /** The script command of [line], or null when the line is not a command. */
  fun command(line: String): ScriptItem? {
    val trimmed = line.trim().removeSuffix(";").trim()
    SET.matchEntire(trimmed)?.let { return ScriptItem.SetVariable(it.groupValues[1], it.groupValues[2].trim()) }
    INCLUDE.matchEntire(trimmed)?.let { return ScriptItem.Include(it.groupValues[1].trim().removeSurrounding("\"").removeSurrounding("'")) }
    return null
  }

  private val SET = Regex("""(?i)@set\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)""")
  private val INCLUDE = Regex("""(?i)@include\s+(.+)""")
}
