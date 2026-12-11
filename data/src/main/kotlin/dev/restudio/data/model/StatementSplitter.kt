package dev.restudio.data.model

import com.intellij.openapi.util.TextRange

/**
 * Finds the SQL statements of a console text.
 *
 * A statement ends at a `;` outside a string, a quoted name and a comment.
 */
object StatementSplitter {
  /** The ranges of the statements, without the `;` and without the blank space around them. Empty statements are not included. */
  fun split(text: CharSequence): List<TextRange> {
    val result = mutableListOf<TextRange>()
    var start = 0
    var i = 0
    while (i < text.length) {
      val c = text[i]
      when {
        c == '\'' || c == '"' || c == '`' -> i = skipQuoted(text, i, c)
        c == '-' && text.startsWith("--", i) -> i = lineEnd(text, i)
        // MySQL comment. In PostgreSQL "#" is an operator, so only a "#" at the start of a line starts a comment.
        c == '#' && atLineStart(text, i) -> i = lineEnd(text, i)
        c == '/' && text.startsWith("/*", i) -> i = text.indexOf("*/", i + 2).let { if (it < 0) text.length else it + 2 }
        c == '$' -> i = skipDollarQuoted(text, i)
        c == ';' -> {
          add(text, start, i, result)
          start = i + 1
          i++
        }
        else -> i++
      }
    }
    add(text, start, text.length, result)
    return result
  }

  /** The statement at [offset]. An offset just after a `;` or in the blank space after it belongs to the statement before. */
  fun at(text: CharSequence, offset: Int, linePerStatement: Boolean = false, requests: Boolean = false): TextRange? {
    val statements = when {
      requests -> requests(text)
      linePerStatement -> lines(text)
      else -> split(text)
    }
    return statements.firstOrNull { offset in it.startOffset..it.endOffset }
           ?: statements.lastOrNull { it.endOffset <= offset }
           ?: statements.firstOrNull()
  }

  /** An HTTP request starts at a line that starts with a method, like in the Kibana Dev Tools. Its body is the lines below it. */
  fun requests(text: CharSequence): List<TextRange> {
    val result = mutableListOf<TextRange>()
    var start = -1
    var lineStart = 0
    while (lineStart <= text.length) {
      val lineEnd = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
      val word = text.subSequence(lineStart, lineEnd).trim().takeWhile { !it.isWhitespace() }.toString().uppercase()
      if (word in REQUEST_METHODS) {
        if (start >= 0) add(text, start, lineStart, result)
        start = lineStart
      }
      lineStart = lineEnd + 1
    }
    if (start >= 0) add(text, start, text.length, result)
    return result
  }

  private val REQUEST_METHODS = setOf("GET", "POST", "PUT", "DELETE", "HEAD", "PATCH")

  /** Each non-blank line that is not a comment is one statement, like in `redis-cli`. */
  fun lines(text: CharSequence): List<TextRange> {
    val result = mutableListOf<TextRange>()
    var start = 0
    while (start <= text.length) {
      val end = text.indexOf('\n', start).let { if (it < 0) text.length else it }
      add(text, start, end, result)
      start = end + 1
    }
    return result
  }

  private fun add(text: CharSequence, from: Int, to: Int, result: MutableList<TextRange>) {
    var start = from
    var end = to
    while (start < end && text[start].isWhitespace()) start++
    while (end > start && text[end - 1].isWhitespace()) end--
    if (start < end && !onlyComments(text.subSequence(start, end))) result += TextRange(start, end)
  }

  private fun onlyComments(text: CharSequence): Boolean =
    text.lines().all { line -> line.isBlank() || line.trimStart().let { it.startsWith("--") || it.startsWith("#") } }

  private fun skipQuoted(text: CharSequence, from: Int, quote: Char): Int {
    var i = from + 1
    while (i < text.length) {
      if (text[i] == quote) {
        // A doubled quote is an escaped quote.
        if (i + 1 < text.length && text[i + 1] == quote) i += 2 else return i + 1
      }
      else if (text[i] == '\\' && quote == '\'') i += 2
      else i++
    }
    return text.length
  }

  private fun atLineStart(text: CharSequence, offset: Int): Boolean {
    var i = offset - 1
    while (i >= 0 && text[i] != '\n') {
      if (!text[i].isWhitespace()) return false
      i--
    }
    return true
  }

  private fun lineEnd(text: CharSequence, from: Int): Int = text.indexOf('\n', from).let { if (it < 0) text.length else it + 1 }

  /** A PostgreSQL dollar-quoted string, for example `$$ ... $$` or `$body$ ... $body$`. A parameter such as `$1` is not one. */
  private fun skipDollarQuoted(text: CharSequence, from: Int): Int {
    val tagEnd = text.indexOf('$', from + 1)
    if (tagEnd < 0) return from + 1
    val tag = text.subSequence(from, tagEnd + 1)
    if (!tag.drop(1).dropLast(1).all { it.isLetterOrDigit() || it == '_' } || tag.getOrNull(1)?.isDigit() == true) return from + 1
    val close = text.indexOf(tag.toString(), tagEnd + 1)
    return if (close < 0) text.length else close + tag.length
  }
}
