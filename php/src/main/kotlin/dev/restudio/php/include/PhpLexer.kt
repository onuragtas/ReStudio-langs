package dev.restudio.php.include

/** The kind of a [PhpToken]. `HTML` is the text outside the PHP tags. `DOC` is a `/** */` comment. The other comments have no token. */
enum class PhpTokenKind { HTML, OPEN_TAG, CLOSE_TAG, VARIABLE, NAME, NUMBER, STRING, DOC, OPERATOR }

/** A token of PHP source. [text] is the source text. A variable keeps its `$`. A name can be qualified (`\App\User`). */
data class PhpToken(val kind: PhpTokenKind, val text: String, val start: Int) {
  val end: Int get() = start + text.length

  fun isOperator(value: String): Boolean = kind == PhpTokenKind.OPERATOR && text == value
  fun isName(vararg values: String): Boolean = kind == PhpTokenKind.NAME && values.any { it.equals(text, ignoreCase = true) }
}

/** Splits PHP source into tokens. It accepts incomplete code: an open string or comment ends at the end of the text. */
object PhpLexer {
  private val OPERATORS = listOf(
    "<<<", "===", "!==", "<=>", "**=", "...", "??=", "?->", "=>", "->", "::", "==", "!=", "<=", ">=", "&&", "||", "??", "++", "--",
    "+=", "-=", "*=", "/=", ".=", "%=", "&=", "|=", "^=",
  )

  fun tokenize(text: CharSequence): List<PhpToken> {
    val source = text.toString()
    val tokens = mutableListOf<PhpToken>()
    fun add(kind: PhpTokenKind, start: Int, end: Int): Int {
      if (end > start) tokens += PhpToken(kind, source.substring(start, end), start)
      return end
    }

    var i = 0
    var php = false
    while (i < source.length) {
      if (!php) {
        val open = openTag(source, i)
        i = add(PhpTokenKind.HTML, i, open ?: source.length)
        if (open == null) break
        i = add(PhpTokenKind.OPEN_TAG, i, i + if (source.startsWith("<?=", i)) 3 else 5)
        php = true
        continue
      }
      val c = source[i]
      i = when {
        c.isWhitespace() -> i + 1
        source.startsWith("?>", i) -> { php = false; add(PhpTokenKind.CLOSE_TAG, i, i + 2) }
        source.startsWith("//", i) || (c == '#' && !source.startsWith("#[", i)) -> lineCommentEnd(source, i)
        source.startsWith("/*", i) -> {
          val end = source.indexOf("*/", i + 2).let { if (it < 0) source.length else it + 2 }
          if (source.startsWith("/**", i)) add(PhpTokenKind.DOC, i, end) else end
        }
        source.startsWith("<<<", i) -> heredocEnd(source, i)?.let { add(PhpTokenKind.STRING, i, it) } ?: add(PhpTokenKind.OPERATOR, i, i + 3)
        c == '\'' || c == '"' || c == '`' -> add(PhpTokenKind.STRING, i, stringEnd(source, i + 1, c))
        c == '$' && i + 1 < source.length && nameStart(source[i + 1]) -> add(PhpTokenKind.VARIABLE, i, nameEnd(source, i + 1))
        nameStart(c) || (c == '\\' && i + 1 < source.length && nameStart(source[i + 1])) -> add(PhpTokenKind.NAME, i, qualifiedNameEnd(source, i))
        c.isDigit() -> add(PhpTokenKind.NUMBER, i, numberEnd(source, i))
        else -> add(PhpTokenKind.OPERATOR, i, i + (OPERATORS.firstOrNull { source.startsWith(it, i) }?.length ?: 1))
      }
    }
    return tokens
  }

  private fun openTag(source: String, from: Int): Int? {
    var i = source.indexOf("<?", from)
    while (i >= 0) {
      if (source.startsWith("<?=", i)) return i
      if (source.startsWith("<?php", i, ignoreCase = true) && (i + 5 == source.length || source[i + 5].isWhitespace())) return i
      i = source.indexOf("<?", i + 2)
    }
    return null
  }

  /** A `?>` in a line comment ends the comment and the PHP code. */
  private fun lineCommentEnd(source: String, from: Int): Int {
    var i = from
    while (i < source.length && source[i] != '\n' && !source.startsWith("?>", i)) i++
    return i
  }

  private fun stringEnd(source: String, from: Int, quote: Char): Int {
    var i = from
    while (i < source.length) {
      if (source[i] == '\\') i++ else if (source[i] == quote) return i + 1
      i++
    }
    return source.length
  }

  private fun heredocEnd(source: String, from: Int): Int? {
    val header = HEREDOC.matchAt(source, from) ?: return null
    val close = Regex("""\n[ \t]*${header.groupValues[1]}\b""").find(source, header.range.last) ?: return source.length
    return close.range.last + 1
  }

  fun nameStart(c: Char): Boolean = c == '_' || c.isLetter() || c.code >= 0x80
  private fun namePart(c: Char): Boolean = nameStart(c) || c.isDigit()

  fun nameEnd(source: CharSequence, from: Int): Int {
    var i = from
    while (i < source.length && namePart(source[i])) i++
    return i
  }

  private fun qualifiedNameEnd(source: String, from: Int): Int {
    var i = if (source[from] == '\\') from + 1 else from
    while (true) {
      i = nameEnd(source, i)
      if (i + 1 < source.length && source[i] == '\\' && nameStart(source[i + 1])) i++ else return i
    }
  }

  private fun numberEnd(source: String, from: Int): Int {
    var i = from
    while (i < source.length && (source[i].isLetterOrDigit() || source[i] == '_' || (source[i] == '.' && source.getOrNull(i + 1)?.isDigit() == true))) i++
    return i
  }

  private val HEREDOC = Regex("""<<<[ \t]*["']?(\w+)["']?[ \t]*\r?\n""")
}
