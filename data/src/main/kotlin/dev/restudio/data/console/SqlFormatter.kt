package dev.restudio.data.console

import dev.restudio.data.jdbc.SqlKeywords

/**
 * A simple SQL formatter for the console. The IDE platform has no SQL language, so the console cannot use the IDE
 * reformat.
 *
 * Each main clause, such as `FROM` or `WHERE`, starts a line. The items of a `SELECT` and a `SET` list, and each `AND`
 * and `OR` of a condition, start an indented line. A subquery gets a deeper indent. The keywords become upper case.
 * Strings, quoted names and comments do not change.
 */
object SqlFormatter {
  private const val INDENT = 2

  private enum class Type { WORD, STRING, COMMENT, LINE_COMMENT, PUNCTUATION }

  private data class Token(val type: Type, val text: String) {
    val upper: String get() = text.uppercase()
    val keyword: Boolean get() = type == Type.WORD && upper in KEYWORDS
  }

  /** One level of parentheses. A subquery level breaks its clauses into lines; another level stays on one line. */
  private class Level(val indent: Int, val subquery: Boolean) {
    var clause = ""
    var between = false
  }

  /** Formats a console text. The `@set` and `@include` lines stay as they are; the SQL between them gets [format]. */
  fun formatScript(text: String): String {
    val parts = mutableListOf<String>()
    val chunk = StringBuilder()
    fun flush() {
      if (chunk.isNotBlank()) parts += format(chunk.toString())
      chunk.clear()
    }
    for (line in text.lines()) {
      if (ScriptParser.command(line) == null) chunk.append(line).append('\n')
      else {
        flush()
        parts += line.trim()
      }
    }
    flush()
    return parts.joinToString("\n") + if (text.endsWith("\n")) "\n" else ""
  }

  fun format(text: String): String {
    val tokens = tokenize(text)
    val out = StringBuilder()
    val levels = ArrayDeque<Level>().apply { add(Level(0, subquery = true)) }
    var previous: Token? = null

    fun trimEnd() {
      while (out.isNotEmpty() && out.last() == ' ') out.setLength(out.length - 1)
    }
    fun newline(indent: Int) {
      trimEnd()
      // A line comment already ended the line.
      if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
      out.append(" ".repeat(indent))
    }
    fun atLineStart() = out.trimEnd(' ').let { it.isEmpty() || it.last() == '\n' }
    fun space() {
      if (out.isNotEmpty() && out.last() != ' ' && out.last() != '\n') out.append(' ')
    }

    var i = 0
    while (i < tokens.size) {
      val token = tokens[i]
      val level = levels.last()
      // A clause of two or three words, such as GROUP BY or LEFT OUTER JOIN.
      val clause = if (level.subquery && token.type == Type.WORD) clauseAt(tokens, i) else null
      when {
        clause != null -> {
          newline(level.indent)
          out.append(clause.first)
          level.clause = clause.first
          level.between = false
          i += clause.second
          previous = tokens[i - 1]
          continue
        }
        token.type == Type.LINE_COMMENT -> {
          space()
          out.append(token.text.trimEnd())
          newline(level.indent + if (level.clause.isEmpty()) 0 else INDENT)
        }
        token.text == "(" -> {
          val next = tokens.getOrNull(i + 1)
          val subquery = next != null && next.upper in setOf("SELECT", "WITH")
          // A function call keeps its parenthesis at the name. A table name in INSERT INTO gets a space.
          val call = previous?.type == Type.WORD && (!previous.keyword || previous.upper in FUNCTIONS) && level.clause != "INSERT INTO"
          if (previous != null && !call && previous.text != "(" && previous.text != ".") space()
          out.append('(')
          levels.addLast(Level(level.indent + 2 * INDENT, subquery))
        }
        token.text == ")" -> {
          val closed = if (levels.size > 1) levels.removeLast() else level
          trimEnd()
          if (closed.subquery) newline(levels.last().indent + INDENT)
          out.append(')')
        }
        token.text == "," -> {
          trimEnd()
          out.append(',')
          if (level.subquery && level.clause in LIST_CLAUSES) newline(level.indent + INDENT) else out.append(' ')
        }
        token.text == ";" -> {
          trimEnd()
          out.append(';')
          while (levels.size > 1) levels.removeLast()
          levels.last().clause = ""
          // A blank line between the statements.
          if (i < tokens.size - 1) out.append("\n\n")
        }
        token.text == "." || token.text == "::" -> {
          trimEnd()
          out.append(token.text)
        }
        token.type == Type.WORD && level.subquery && (token.upper == "AND" || token.upper == "OR") && level.clause in CONDITION_CLAUSES && !level.between -> {
          newline(level.indent + INDENT)
          out.append(token.upper)
        }
        else -> {
          if (!atLineStart() && previous?.text != "(" && previous?.text != "." && previous?.text != "::") space()
          out.append(if (token.keyword) token.upper else token.text)
          if (token.type == Type.WORD) {
            if (token.upper == "BETWEEN") level.between = true
            else if (token.upper == "AND") level.between = false
          }
        }
      }
      previous = token
      i++
    }
    trimEnd()
    return out.toString()
  }

  /** The clause that starts at [index], with the number of its words, or null. */
  private fun clauseAt(tokens: List<Token>, index: Int): Pair<String, Int>? {
    for (words in CLAUSES) {
      if (words.indices.all { tokens.getOrNull(index + it)?.let { t -> t.type == Type.WORD && t.upper == words[it] } == true }) {
        return words.joinToString(" ") to words.size
      }
    }
    return null
  }

  private fun tokenize(text: String): List<Token> {
    val tokens = mutableListOf<Token>()
    var i = 0
    while (i < text.length) {
      val c = text[i]
      val start = i
      when {
        c.isWhitespace() -> {
          i++
          continue
        }
        c == '-' && text.startsWith("--", i) || c == '#' && atLineStart(text, i) -> {
          i = text.indexOf('\n', i).let { if (it < 0) text.length else it }
          tokens += Token(Type.LINE_COMMENT, text.substring(start, i))
          continue
        }
        c == '/' && text.startsWith("/*", i) -> {
          i = text.indexOf("*/", i + 2).let { if (it < 0) text.length else it + 2 }
          tokens += Token(Type.COMMENT, text.substring(start, i))
          continue
        }
        c == '\'' || c == '"' || c == '`' -> i = skipQuoted(text, i, c)
        c == '[' -> i = text.indexOf(']', i).let { if (it < 0) text.length else it + 1 }
        c == '$' && dollarTag(text, i) != null -> {
          val tag = dollarTag(text, i)!!
          val close = text.indexOf(tag, i + tag.length)
          i = if (close < 0) text.length else close + tag.length
        }
        c.isLetterOrDigit() || c == '_' || c == '@' || c == '$' || c == '#' -> {
          while (i < text.length && (text[i].isLetterOrDigit() || text[i] in "_$#@")) i++
          // A number with a decimal part.
          if (c.isDigit() && i < text.length && text[i] == '.' && text.getOrNull(i + 1)?.isDigit() == true) {
            i++
            while (i < text.length && text[i].isDigit()) i++
          }
          tokens += Token(Type.WORD, text.substring(start, i))
          continue
        }
        c == ':' && text.startsWith("::", i) -> i += 2
        c == ':' && text.getOrNull(i + 1)?.let { it.isLetter() || it == '_' } == true -> {
          i++
          while (i < text.length && (text[i].isLetterOrDigit() || text[i] == '_')) i++
          tokens += Token(Type.WORD, text.substring(start, i))
          continue
        }
        c in "<>!=|&" -> {
          i++
          while (i < text.length && text[i] in "<>=|&") i++
        }
        else -> i++
      }
      val value = text.substring(start, i)
      tokens += Token(if (value.first() in "'\"`[$") Type.STRING else Type.PUNCTUATION, value)
    }
    return tokens
  }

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

  private fun dollarTag(text: String, from: Int): String? {
    val end = text.indexOf('$', from + 1)
    if (end < 0) return null
    val tag = text.substring(from, end + 1)
    return tag.takeIf { it.drop(1).dropLast(1).all { c -> c.isLetterOrDigit() || c == '_' } && it.getOrNull(1)?.isDigit() != true }
  }

  private fun atLineStart(text: String, offset: Int): Boolean {
    var i = offset - 1
    while (i >= 0 && text[i] != '\n') {
      if (!text[i].isWhitespace()) return false
      i--
    }
    return true
  }

  private val FUNCTIONS = setOf("COUNT", "SUM", "AVG", "MIN", "MAX", "COALESCE", "CAST", "NOW", "EXISTS")
  private val KEYWORDS = SqlKeywords.ALL.toSet() + setOf("OVER", "PARTITION", "LATERAL", "NULLS", "FIRST", "LAST", "IF", "REPLACE", "ILIKE")

  /** The clauses that start a line, the longest first. */
  private val CLAUSES = listOf(
    "LEFT OUTER JOIN", "RIGHT OUTER JOIN", "FULL OUTER JOIN", "INSERT INTO", "DELETE FROM", "GROUP BY", "ORDER BY", "UNION ALL",
    "LEFT JOIN", "RIGHT JOIN", "FULL JOIN", "INNER JOIN", "CROSS JOIN", "ON CONFLICT",
    "SELECT", "FROM", "WHERE", "HAVING", "LIMIT", "OFFSET", "UNION", "INTERSECT", "EXCEPT", "VALUES", "SET", "UPDATE", "JOIN",
    "RETURNING", "WITH",
  ).map { it.split(' ') }

  private val LIST_CLAUSES = setOf("SELECT", "SET", "GROUP BY")
  private val CONDITION_CLAUSES = setOf("WHERE", "HAVING", "JOIN", "LEFT JOIN", "RIGHT JOIN", "FULL JOIN", "INNER JOIN", "LEFT OUTER JOIN", "RIGHT OUTER JOIN", "FULL OUTER JOIN")
}
