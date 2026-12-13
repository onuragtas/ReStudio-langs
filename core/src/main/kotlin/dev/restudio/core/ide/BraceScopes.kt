package dev.restudio.core.ide

/**
 * A block between `{` and `}` in code.
 *
 * [headerOffset] is the first character of the line that opens the block. When the `{` stands alone on its line,
 * the header is the line before it, for example `public function a()`. [endOffset] is after the `}`.
 */
data class BraceScope(val headerOffset: Int, val openOffset: Int, val endOffset: Int)

/**
 * The lexical rules of a language for [BraceScopes]: the comments and the strings, in which a brace does not count.
 *
 * [lineComments] start a comment to the line end. [quotes] start a string with `\` escapes. A string of
 * [lineQuotes] also ends at the line end, so a lone quote in a comment-like text breaks only one line. [rawQuotes]
 * start a string without escapes, for example the Go raw string.
 */
open class BraceSyntax(
  val lineComments: List<String> = listOf("//"),
  val blockComments: Boolean = true,
  val quotes: String = "\"'",
  val lineQuotes: Boolean = true,
  val rawQuotes: String = "",
) {
  /** The offset of the first code character. A template language can skip the text before its code. */
  open fun codeStart(text: CharSequence): Int = 0

  /** Skips a construct of the language at [offset]. Returns the offset after it, or -1. The generic rules come after it. */
  open fun skip(text: CharSequence, offset: Int): Int = -1

  /** The end of a line comment that starts at [from]. */
  open fun lineCommentEnd(text: CharSequence, from: Int): Int = BraceScopes.lineEnd(text, from)
}

/** Finds the blocks of a file without a parser. A block on one line is not a scope. */
object BraceScopes {
  fun find(text: CharSequence, syntax: BraceSyntax): List<BraceScope> {
    val scopes = mutableListOf<BraceScope>()
    val open = ArrayDeque<Int>()
    val n = text.length
    var i = syntax.codeStart(text)
    while (i in 0 until n) {
      val skipped = syntax.skip(text, i)
      if (skipped >= 0) {
        i = maxOf(skipped, i + 1)
        continue
      }
      val c = text[i]
      val comment = syntax.lineComments.firstOrNull { text.startsWith(it, i) }
      when {
        comment != null -> i = syntax.lineCommentEnd(text, i + comment.length)
        syntax.blockComments && text.startsWith("/*", i) -> i = indexOf(text, "*/", i + 2).let { if (it < 0) n else it + 2 }
        c in syntax.rawQuotes -> i = indexOf(text, c.toString(), i + 1).let { if (it < 0) n else it + 1 }
        c in syntax.quotes -> i = stringEnd(text, i + 1, c, syntax.lineQuotes)
        c == '{' -> { open.addLast(i); i++ }
        c == '}' -> {
          val start = open.removeLastOrNull()
          if (start != null && !sameLine(text, start, i)) scopes += BraceScope(headerOffset(text, start), start, i + 1)
          i++
        }
        else -> i++
      }
    }
    return scopes.sortedBy { it.openOffset }
  }

  /** Returns the scopes that contain [offset], from the outer one to the inner one. */
  fun around(scopes: List<BraceScope>, offset: Int): List<BraceScope> =
    scopes.filter { it.openOffset < offset && offset < it.endOffset }

  private fun headerOffset(text: CharSequence, brace: Int): Int {
    val lineStart = lineStart(text, brace)
    val first = firstNonBlank(text, lineStart)
    if (first != brace || lineStart == 0) return first
    // The brace stands alone. The header is the previous line that has text.
    var previous = lineStart(text, lineStart - 1)
    while (previous > 0 && firstNonBlank(text, previous) >= lineEnd(text, previous)) previous = lineStart(text, previous - 1)
    val header = firstNonBlank(text, previous)
    return if (header < lineEnd(text, previous)) header else first
  }

  fun lineStart(text: CharSequence, offset: Int): Int {
    var i = offset
    while (i > 0 && text[i - 1] != '\n') i--
    return i
  }

  fun lineEnd(text: CharSequence, offset: Int): Int {
    var i = offset
    while (i < text.length && text[i] != '\n') i++
    return i
  }

  fun firstNonBlank(text: CharSequence, lineStart: Int): Int {
    var i = lineStart
    while (i < text.length && (text[i] == ' ' || text[i] == '\t' || text[i] == '\r')) i++
    return i
  }

  private fun sameLine(text: CharSequence, a: Int, b: Int): Boolean = (a until b).none { text[it] == '\n' }

  private fun stringEnd(text: CharSequence, from: Int, quote: Char, lineOnly: Boolean): Int {
    var i = from
    while (i < text.length) {
      when (text[i]) {
        '\\' -> i += 2
        quote -> return i + 1
        '\n' -> if (lineOnly) return i else i++
        else -> i++
      }
    }
    return text.length
  }

  fun indexOf(text: CharSequence, value: String, from: Int): Int {
    var i = from
    while (i <= text.length - value.length) {
      if (text.startsWith(value, i)) return i
      i++
    }
    return -1
  }
}

/** Go: `//` and `/* */` comments, strings and runes on one line, and raw strings in backquotes. */
object GoBraceSyntax : BraceSyntax(rawQuotes = "`")

/**
 * JavaScript and TypeScript: template literals in backquotes can have more than one line. A regular expression
 * literal, for example `/\{/g`, can hold a brace or a quote.
 */
object ScriptBraceSyntax : BraceSyntax() {
  /** The words after which a `/` starts a regular expression, not a division. */
  private val regexKeywords = setOf(
    "return", "typeof", "instanceof", "in", "of", "new", "delete", "void", "throw", "case", "do", "else", "yield", "await",
  )

  override fun skip(text: CharSequence, offset: Int): Int {
    if (text[offset] == '/') return regexEnd(text, offset)
    if (text[offset] != '`') return -1
    return templateEnd(text, offset + 1)
  }

  /**
   * Skips the rest of a template literal. [from] is after the backquote. The code in a `${...}` can hold strings and
   * other template literals, so the scanner follows them to find the `}` that ends the code.
   */
  private fun templateEnd(text: CharSequence, from: Int): Int {
    var i = from
    while (i < text.length) {
      when {
        text[i] == '\\' -> i += 2
        text[i] == '`' -> return i + 1
        text.startsWith("${'$'}{", i) -> i = interpolationEnd(text, i + 2)
        else -> i++
      }
    }
    return text.length
  }

  /** Skips the code of a `${...}`. [from] is after the `{`. Returns the offset after the `}` that closes it. */
  private fun interpolationEnd(text: CharSequence, from: Int): Int {
    var depth = 0
    var i = from
    while (i < text.length) {
      when (val c = text[i]) {
        '`' -> i = templateEnd(text, i + 1)
        '"', '\'' -> i = quotedEnd(text, i + 1, c)
        '{' -> { depth++; i++ }
        '}' -> if (depth == 0) return i + 1 else { depth--; i++ }
        else -> i++
      }
    }
    return text.length
  }

  private fun quotedEnd(text: CharSequence, from: Int, quote: Char): Int {
    var i = from
    while (i < text.length) {
      when (text[i]) {
        '\\' -> i += 2
        quote, '\n' -> return i + 1
        else -> i++
      }
    }
    return text.length
  }

  /**
   * Skips a regular expression literal that starts at [offset]. Returns -1 for a comment or a division. The literal
   * ends at the first `/` that is not escaped and not in a `[...]` class. It cannot go past the line end.
   */
  private fun regexEnd(text: CharSequence, offset: Int): Int {
    val next = text.getOrNull(offset + 1)
    if (next == '/' || next == '*' || !regexCanStart(text, offset)) return -1
    var i = offset + 1
    var inClass = false
    while (i < text.length) {
      when (text[i]) {
        '\\' -> i++
        '\n' -> return i
        '[' -> inClass = true
        ']' -> inClass = false
        '/' -> if (!inClass) return i + 1
      }
      i++
    }
    return text.length
  }

  /** True when the code before [offset] ends with an operator, a bracket that opens, or a keyword, not a value. */
  private fun regexCanStart(text: CharSequence, offset: Int): Boolean {
    var i = offset - 1
    while (i >= 0 && text[i].isWhitespace()) i--
    if (i < 0) return true
    val c = text[i]
    // `x++ / 2` and `x-- / 2` are divisions.
    if ((c == '+' || c == '-') && i > 0 && text[i - 1] == c) return false
    if (c in "(,=:[!&|?{};+-*%<>~^") return true
    if (!c.isLetter()) return false
    var start = i
    while (start > 0 && text[start - 1].isLetterOrDigit()) start--
    if (start > 0 && (text[start - 1] == '.' || text[start - 1] == '$' || text[start - 1] == '_')) return false
    return text.subSequence(start, i + 1).toString() in regexKeywords
  }
}

/** CSS: only `/* */` comments. A `//` in CSS is not a comment, for example in `url(//host/a.png)`. */
object CssBraceSyntax : BraceSyntax(lineComments = emptyList())

/** SCSS and Less: `//` and `/* */` comments. */
object ScssBraceSyntax : BraceSyntax()

/** C#: verbatim strings (`@"..."`, with `""` for a quote) and raw strings (`"""..."""`) can have more than one line. */
object CSharpBraceSyntax : BraceSyntax() {
  override fun skip(text: CharSequence, offset: Int): Int {
    var i = offset
    // The prefixes of the interpolated and the verbatim strings: $, @, $@, @$, $$.
    while (i < text.length && i - offset < 3 && (text[i] == '$' || text[i] == '@')) i++
    if (i >= text.length || text[i] != '"') return -1
    val verbatim = (offset until i).any { text[it] == '@' }
    if (text.startsWith("\"\"\"", i)) {
      var quotes = 0
      while (i + quotes < text.length && text[i + quotes] == '"') quotes++
      val end = BraceScopes.indexOf(text, "\"".repeat(quotes), i + quotes)
      return if (end < 0) text.length else end + quotes
    }
    if (!verbatim) return -1
    i++
    while (i < text.length) {
      if (text[i] == '"') {
        if (i + 1 < text.length && text[i + 1] == '"') i += 2 else return i + 1
      } else {
        i++
      }
    }
    return text.length
  }
}
