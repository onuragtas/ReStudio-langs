package dev.restudio.core.doc

import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.markdown.utils.doc.DocMarkdownToHtmlConverter
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import dev.restudio.core.CoreBundle

/** Renders the text of a documentation comment as HTML, in the layout of a rendered Javadoc. */
class CommentHtml(private val project: Project, private val style: CommentStyle) {
  private class Tag(val name: String, val text: String)

  fun render(text: String): String {
    if (style == CommentStyle.GO) return content(goMarkdown(text))
    val (description, tags) = split(text)
    val sections = LinkedHashMap<String, MutableList<String>>()
    val flags = mutableListOf<String>()
    for (tag in tags) {
      if (tag.text.isBlank()) {
        if (tag.name.lowercase() != "inheritdoc") flags.add(code("@" + tag.name)) else flags.add(0, escape(CoreBundle.message("doc.inheritdoc")))
        continue
      }
      val (label, body) = section(tag)
      sections.getOrPut(label) { mutableListOf() }.add(body)
    }
    if (flags.isNotEmpty()) sections.getOrPut(CoreBundle.message("doc.section.tags")) { mutableListOf() }.add("<p>" + flags.joinToString(", ") + "</p>")
    return buildString {
      append(content(description))
      if (sections.isEmpty()) return@buildString
      append(DocumentationMarkup.SECTIONS_START)
      for ((label, bodies) in sections) {
        append(DocumentationMarkup.SECTION_HEADER_START).append(escape(label)).append(DocumentationMarkup.SECTION_SEPARATOR)
        bodies.forEach(::append)
        append(DocumentationMarkup.SECTION_END).append("</tr>")
      }
      append(DocumentationMarkup.SECTIONS_END)
    }
  }

  /** The description and the block tags. A line in a code fence never starts a tag. */
  private fun split(text: String): Pair<String, List<Tag>> {
    val description = StringBuilder()
    val tags = mutableListOf<Pair<String, StringBuilder>>()
    var isInFence = false
    for (line in text.lines()) {
      val match = if (isInFence) null else TAG.matchEntire(line.trimStart())
      if (line.trimStart().startsWith("```")) isInFence = !isInFence
      if (match != null) tags.add(match.groupValues[1] to StringBuilder(match.groupValues[2]))
      else (tags.lastOrNull()?.second ?: description).append('\n').append(line)
    }
    return description.toString().trim('\n') to tags.map { (name, body) -> Tag(name, body.toString().trimEnd()) }
  }

  private fun section(tag: Tag): Pair<String, String> {
    val text = tag.text.trim()
    return when (tag.name.lowercase()) {
      "param", "arg", "argument" -> CoreBundle.message("doc.section.params") to named(text)
      "property", "prop", "property-read", "property-write" -> CoreBundle.message("doc.section.properties") to named(text)
      "template", "typeparam", "template-covariant", "template-contravariant" -> CoreBundle.message("doc.section.type.params") to first(text)
      "return", "returns" -> CoreBundle.message("doc.section.returns") to typed(text)
      "throws", "exception" -> CoreBundle.message("doc.section.throws") to typed(text, isAlwaysTyped = !text.contains(' '))
      "var", "type" -> CoreBundle.message("doc.section.type") to typed(text)
      "example" -> CoreBundle.message("doc.section.example") to example(tag.text)
      "see", "link", "uses" -> CoreBundle.message("doc.section.see.also") to reference(text)
      "deprecated" -> CoreBundle.message("doc.section.deprecated") to markdown(text)
      "since" -> CoreBundle.message("doc.section.since") to markdown(text)
      "author" -> CoreBundle.message("doc.section.author") to "<p>${escape(text)}</p>"
      // For example `@method static Builder query()`: the text is code, so no Markdown.
      else -> "@${tag.name}" to "<p>${escape(text)}</p>"
    }
  }

  /** `Type $name text` of PHPDoc, `{Type} [name=1] - text` of JSDoc, `name - text` of TSDoc. */
  private fun named(text: String): String {
    var (type, rest) = type(text)
    if (style == CommentStyle.PHP_DOC && type == null && !PHP_NAME.matchesAt(text, 0)) {
      val end = typeEnd(text)
      type = text.substring(0, end)
      rest = text.substring(end).trim()
    }
    val end = if (rest.startsWith("[")) rest.indexOf(']').let { if (it < 0) rest.length else it + 1 } else rest.indexOfFirst(Char::isWhitespace).let { if (it < 0) rest.length else it }
    val name = rest.substring(0, end)
    val parts = listOfNotNull(name.takeIf(String::isNotEmpty)?.let(::code), type?.let { gray(escape(it)) })
    return line(parts.joinToString(" "), rest.substring(end))
  }

  private fun first(text: String): String {
    val (type, rest) = type(text)
    val end = rest.indexOfFirst(Char::isWhitespace).let { if (it < 0) rest.length else it }
    return line(listOfNotNull(code(rest.substring(0, end)), type?.let { gray(escape(it)) }).joinToString(" "), rest.substring(end))
  }

  private fun typed(text: String, isAlwaysTyped: Boolean = false): String {
    val (type, rest) = type(text)
    if (type != null) return line(code(type), rest)
    if (style != CommentStyle.PHP_DOC && !isAlwaysTyped) return markdown(text)
    val end = typeEnd(text)
    return line(code(text.substring(0, end)), text.substring(end))
  }

  /** The type in braces at the start of a JSDoc tag, and the text after it. */
  private fun type(text: String): Pair<String?, String> {
    if (!text.startsWith("{") || text.startsWith("{@")) return null to text
    val end = typeEnd(text)
    return text.substring(1, maxOf(1, end - 1)).trim() to text.substring(end).trim()
  }

  /** The end of the type at the start of [text]. A type can hold spaces in brackets: `array<string, int>`. */
  private fun typeEnd(text: String): Int {
    var depth = 0
    for ((index, char) in text.withIndex()) {
      when {
        char in "<({[" -> depth++
        char in ">)}]" && !(char == '>' && text.getOrNull(index - 1) in setOf('-', '=')) -> depth--
        char.isWhitespace() && depth <= 0 -> return index
      }
    }
    return text.length
  }

  private fun example(text: String): String {
    val body = text.trim('\n').trimIndent()
    return if (body.contains("```")) markdown(body) else "<pre><code>" + escape(body) + "</code></pre>"
  }

  private fun reference(text: String): String {
    if (text.startsWith("{@") || text.contains("](") || text.startsWith("<")) return markdown(text)
    val end = text.indexOfFirst(Char::isWhitespace).let { if (it < 0) text.length else it }
    val target = text.substring(0, end)
    return line(if (URL.matches(target)) "<a href=\"${escape(target)}\">${escape(target)}</a>" else code(target), text.substring(end))
  }

  /** `name – text`. The text stays on the line of the name when it is one paragraph. */
  private fun line(name: String, text: String): String {
    val rest = text.trim().removePrefix("-").trim()
    if (rest.isEmpty()) return "<p>$name</p>"
    val html = markdown(rest)
    return if (html.startsWith("<p>")) "<p>$name – " + html.removePrefix("<p>") else "<p>$name</p>$html"
  }

  private fun content(text: String): String =
    DocumentationMarkup.CONTENT_START + (if (text.isBlank()) "" else markdown(text)) + DocumentationMarkup.CONTENT_END

  private fun markdown(text: String): String =
    DocMarkdownToHtmlConverter.convert(project, INLINE_TAG.replace(text) { inline(it.groupValues[1], it.groupValues[2].trim()) }).trim()

  /** `{@link Target text}`. The target is not a link: the plugin does not resolve it. A URL is a link. */
  private fun inline(tag: String, text: String): String {
    if (text.isEmpty()) return if (tag.equals("inheritDoc", ignoreCase = true)) CoreBundle.message("doc.inheritdoc") else ""
    val target = text.substringBefore('|').trim().substringBefore(' ')
    val label = text.removePrefix(target).trim().removePrefix("|").trim()
    return when {
      URL.matches(target) -> "[${label.ifEmpty { target }}]($target)"
      tag.startsWith("link") || tag == "see" -> if (label.isEmpty()) "`$target`" else label
      else -> "`$text`"
    }
  }

  /** The Go comment syntax is almost Markdown. A `[Name]` is a link to a symbol, and an indented line is code. */
  private fun goMarkdown(text: String): String {
    val result = mutableListOf<String>()
    var wasCode = false
    for (line in text.lines()) {
      val isIndented = line.startsWith("\t") || line.startsWith("  ")
      val isList = isIndented && GO_LIST.matchesAt(line.trimStart(), 0)
      val isCode = isIndented && !isList && line.isNotBlank() && (wasCode || result.lastOrNull().isNullOrBlank())
      when {
        isCode -> {
          if (!wasCode) result.add("")
          result.add("    " + line.removePrefix("\t"))
        }
        isList -> result.add(line.trimStart())
        else -> result.add(GO_LINK.replace(line) { "`${it.groupValues[1]}`" })
      }
      if (line.isNotBlank()) wasCode = isCode
    }
    return result.joinToString("\n")
  }

  private companion object {
    val TAG = Regex("@([A-Za-z][\\w-]*(?:\\\\\\w+)*)(?:[\\s:(](.*))?")
    val INLINE_TAG = Regex("\\{@(\\w+)([^}]*)}")
    val PHP_NAME = Regex("&?(?:\\.\\.\\.)?\\$\\w+")
    val URL = Regex("https?://\\S+")
    val GO_LINK = Regex("\\[(\\*?[A-Za-z_][\\w./]*)](?![(:\\[])")
    val GO_LIST = Regex("(?:[-*+•]|\\d+[.)])\\s")

    fun escape(text: String): String = StringUtil.escapeXmlEntities(text)
    fun code(text: String): String = "<code>" + escape(text) + "</code>"
    fun gray(html: String): String = DocumentationMarkup.GRAYED_START + html + DocumentationMarkup.GRAYED_END
  }
}
