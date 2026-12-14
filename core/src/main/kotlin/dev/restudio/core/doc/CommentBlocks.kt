package dev.restudio.core.doc

import com.intellij.openapi.util.TextRange

/** The comment styles that the rendered view supports, with the file extensions that use them. */
enum class CommentStyle(vararg val extensions: String) {
  PHP_DOC("php", "phtml"),
  JS_DOC("js", "jsx", "mjs", "cjs", "ts", "tsx", "mts", "cts", "vue"),
  GO("go");

  companion object {
    fun of(fileName: String): CommentStyle? {
      val extension = fileName.substringAfterLast('.', "").lowercase()
      return entries.firstOrNull { extension in it.extensions }
    }
  }
}

/**
 * One documentation comment.
 *
 * [range] is the comment in the file. [ownerRange] is the first line after it, or `null`. [text] has no comment signs.
 */
data class CommentBlock(val range: TextRange, val ownerRange: TextRange?, val text: String)

/** Finds the documentation comments in a file text. The files have no PSI (TextMate), so the platform cannot find them. */
object CommentBlocks {
  private val GO_DECLARATION = Regex("(?:package|func|type|var|const)\\b.*")
  private val GO_DIRECTIVE = Regex("//(?:[a-z0-9]+:|nolint|line |export |\\s*\\+build).*")
  private val ONE_TAG = Regex("@[\\w-]+\\b[^\\n]*")

  fun find(text: CharSequence, style: CommentStyle): List<CommentBlock> {
    val lines = lines(text)
    return if (style == CommentStyle.GO) go(text, lines) else stars(text, lines)
  }

  /** The star comments (PHPDoc and JSDoc) that have their lines for themselves. */
  private fun stars(text: CharSequence, lines: List<TextRange>): List<CommentBlock> {
    val result = mutableListOf<CommentBlock>()
    var index = 0
    while (index < lines.size) {
      val first = lines[index]
      val start = contentStart(text, first)
      if (!text.startsWith("/**", start) || text.startsWith("/**/", start)) {
        index++
        continue
      }
      val close = text.indexOf("*/", start + 3)
      if (close < 0) break
      val end = close + 2
      while (lines[index].endOffset < end) index++
      val isAlone = text.subSequence(end, lines[index].endOffset).isBlank()
      val body = body(text.subSequence(start + 3, close).toString())
      // A one-line type comment such as `@var Order $order` is shorter and clearer as text.
      if (isAlone && body.isNotBlank() && !ONE_TAG.matches(body)) {
        result.add(CommentBlock(TextRange(start, end), owner(text, lines, index + 1), body))
      }
      index++
    }
    return result
  }

  private fun body(raw: String): String = raw.lines().joinToString("\n") { line ->
    val trimmed = line.trimStart()
    if (trimmed.startsWith("*")) trimmed.substring(1).removePrefix(" ") else trimmed
  }.trimEnd().trimStart('\n', ' ')

  /** The `//` lines directly above a declaration on the top level. */
  private fun go(text: CharSequence, lines: List<TextRange>): List<CommentBlock> {
    val result = mutableListOf<CommentBlock>()
    var index = 0
    while (index < lines.size) {
      val first = index
      while (index < lines.size && text.startsWith("//", lines[index].startOffset)) index++
      if (index == first) {
        index++
        continue
      }
      val owner = lines.getOrNull(index)?.takeIf { GO_DECLARATION.matches(it.subSequence(text)) } ?: continue
      var last = index - 1
      while (last >= first && GO_DIRECTIVE.matches(lines[last].subSequence(text))) last--
      var begin = first
      while (begin <= last && GO_DIRECTIVE.matches(lines[begin].subSequence(text))) begin++
      if (begin > last) continue
      val body = lines.subList(begin, last + 1).joinToString("\n") { it.subSequence(text).substring(2).removePrefix(" ") }
      if (body.isBlank()) continue
      result.add(CommentBlock(TextRange(lines[begin].startOffset, trimmedEnd(text, lines[last])), TextRange(owner.startOffset, trimmedEnd(text, owner)), body))
    }
    return result
  }

  private fun owner(text: CharSequence, lines: List<TextRange>, from: Int): TextRange? {
    for (index in from until lines.size) {
      val line = lines[index]
      if (line.subSequence(text).isBlank()) continue
      return TextRange(contentStart(text, line), trimmedEnd(text, line))
    }
    return null
  }

  private fun lines(text: CharSequence): List<TextRange> {
    val result = mutableListOf<TextRange>()
    var start = 0
    for (index in 0..text.length) {
      if (index < text.length && text[index] != '\n') continue
      result.add(TextRange(start, index))
      start = index + 1
    }
    return result
  }

  private fun contentStart(text: CharSequence, line: TextRange): Int {
    var start = line.startOffset
    while (start < line.endOffset && (text[start] == ' ' || text[start] == '\t')) start++
    return start
  }

  private fun trimmedEnd(text: CharSequence, line: TextRange): Int {
    var end = line.endOffset
    while (end > line.startOffset && text[end - 1].isWhitespace()) end--
    return end
  }

  private fun CharSequence.substring(from: Int): String = subSequence(from, length).toString()
}
