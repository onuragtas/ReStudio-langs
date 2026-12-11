package dev.restudio.dotnet.doc

import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import dev.restudio.dotnet.DotnetBundle
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.ErrorHandler
import org.xml.sax.InputSource
import org.xml.sax.SAXParseException
import java.io.StringReader
import java.util.regex.Pattern
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Finds the C# XML documentation comments (`///` lines) in a file text and renders them as HTML.
 *
 * The C# files have no PSI (TextMate), so the platform cannot find the comments itself.
 * The HTML uses the [DocumentationMarkup] layout, so the editor shows it like a rendered Javadoc.
 */
object CSharpDocComments {
  /**
   * One `///` comment block.
   *
   * [range] starts at the first `///` and stops at the end of the text on the last line.
   * [ownerRange] is the first line after the block that is not blank and not an attribute, or `null`.
   * [xml] is the comment text without the `///` prefixes.
   */
  data class Block(val range: TextRange, val ownerRange: TextRange?, val xml: String)

  /** Returns the `///` blocks of [text] in their order. A `////` line is not a documentation comment. */
  fun blocks(text: CharSequence): List<Block> {
    val lines = lines(text)
    val result = mutableListOf<Block>()
    var index = 0
    while (index < lines.size) {
      if (docStart(text, lines[index]) < 0) {
        index++
        continue
      }
      val first = index
      while (index < lines.size && docStart(text, lines[index]) >= 0) index++
      val blockLines = lines.subList(first, index)
      val xml = blockLines.joinToString("\n") { line ->
        val content = text.subSequence(docStart(text, line) + 3, line.endOffset).toString()
        content.removePrefix(" ")
      }
      val start = docStart(text, blockLines.first())
      val end = trimmedEnd(text, blockLines.last())
      result.add(Block(TextRange(start, end), owner(text, lines, index), xml))
    }
    return result
  }

  /**
   * Renders the XML of one comment as HTML for the editor.
   * When the XML is not well formed, it shows the text of the comment without the tags.
   */
  fun render(xml: String): String {
    val root = parse(xml) ?: return DocumentationMarkup.CONTENT_START + plainText(xml) + DocumentationMarkup.CONTENT_END
    val content = StringBuilder()
    val sections = LinkedHashMap<String, StringBuilder>()
    val loose = mutableListOf<Node>()

    fun flushLoose() {
      flow(loose, content)
      loose.clear()
    }

    for (child in root.childNodes.asList()) {
      val element = child as? Element
      when (element?.tagName) {
        "summary", "remarks" -> {
          flushLoose()
          flow(element.childNodes.asList(), content)
        }
        "param" -> section(sections, "doc.section.params").append(named(code(element.getAttribute("name")), element))
        "typeparam" -> section(sections, "doc.section.type.params").append(named(code(element.getAttribute("name")), element))
        "exception" -> section(sections, "doc.section.throws").append(named(code(crefText(element.getAttribute("cref"))), element))
        "returns" -> section(sections, "doc.section.returns").append(block(element))
        "value" -> section(sections, "doc.section.value").append(block(element))
        "example" -> section(sections, "doc.section.example").append(block(element))
        "seealso" -> {
          val list = section(sections, "doc.section.see.also")
          if (list.isNotEmpty()) list.append(", ")
          list.append(reference(element))
        }
        else -> loose.add(child)
      }
    }
    flushLoose()

    return buildString {
      append(DocumentationMarkup.CONTENT_START).append(content).append(DocumentationMarkup.CONTENT_END)
      if (sections.isNotEmpty()) {
        append(DocumentationMarkup.SECTIONS_START)
        for ((label, body) in sections) {
          append(DocumentationMarkup.SECTION_HEADER_START).append(StringUtil.escapeXmlEntities(label))
          append(DocumentationMarkup.SECTION_SEPARATOR).append(body).append(DocumentationMarkup.SECTION_END).append("</tr>")
        }
        append(DocumentationMarkup.SECTIONS_END)
      }
    }
  }

  /**
   * The short text of a `cref`: no `T:`/`M:` prefix and no namespace.
   * A member keeps its type, for example `OrderCallbackDetail.KkBankCode`. `{T}` becomes `<T>`.
   */
  fun crefText(cref: String): String {
    var name = cref.trim()
    if (name.length > 2 && name[1] == ':') name = name.substring(2)
    val parameters = name.indexOf('(')
    val suffix = if (parameters >= 0) "()" else ""
    if (parameters >= 0) name = name.substring(0, parameters)
    val segments = splitTopLevel(name)
    val shown = if (segments.size >= 3) segments.takeLast(2) else segments
    return shown.joinToString(".").replace('{', '<').replace('}', '>') + suffix
  }

  private val BLOCK_TAGS = setOf("para", "list", "code")
  private val STYLE_TAGS = setOf("b", "i", "u", "em", "strong")
  private val TAG_START: Pattern = Pattern.compile("<(?:!|/?([A-Za-z]+))")
  private val KNOWN_TAGS = setOf(
    "summary", "remarks", "param", "typeparam", "returns", "value", "exception", "example", "seealso", "see", "c", "code",
    "para", "list", "listheader", "item", "term", "description", "paramref", "typeparamref", "inheritdoc", "include",
    "permission", "br", "a", "b", "i", "u", "em", "strong",
  )
  private val ENTITY: Pattern = Pattern.compile("&(?:amp|lt|gt|quot|apos|#[0-9]+|#x[0-9a-fA-F]+);")

  private fun section(sections: MutableMap<String, StringBuilder>, key: String): StringBuilder =
    sections.getOrPut(DotnetBundle.message(key)) { StringBuilder() }

  private fun named(name: String, element: Element): String = "<p>$name – ${inlineContent(element)}</p>"

  private fun block(element: Element): String = StringBuilder().also { flow(element.childNodes.asList(), it) }.toString()

  /** Writes [nodes] as paragraphs: the inline runs go into `<p>`, a `para`, `list` or `code` element is a block. */
  private fun flow(nodes: List<Node>, out: StringBuilder) {
    val run = StringBuilder()
    fun flush() {
      val text = run.toString().trim()
      if (text.isNotEmpty()) out.append("<p>").append(text).append("</p>")
      run.setLength(0)
    }
    for (node in nodes) {
      val element = node as? Element
      if (element != null && element.tagName in BLOCK_TAGS) {
        flush()
        when (element.tagName) {
          "para" -> flow(element.childNodes.asList(), out)
          "list" -> list(element, out)
          else -> out.append("<pre><code>").append(StringUtil.escapeXmlEntities(element.textContent.trimIndent())).append("</code></pre>")
        }
      }
      else {
        inline(node, run)
      }
    }
    flush()
  }

  private fun inlineContent(element: Element): String {
    if (element.childNodes.asList().any { it is Element && it.tagName in BLOCK_TAGS }) return block(element)
    return StringBuilder().also { out -> element.childNodes.asList().forEach { inline(it, out) } }.toString().trim()
  }

  private fun inline(node: Node, out: StringBuilder) {
    if (node.nodeType == Node.TEXT_NODE || node.nodeType == Node.CDATA_SECTION_NODE) {
      out.append(StringUtil.escapeXmlEntities(node.nodeValue.replace(Regex("\\s+"), " ")))
      return
    }
    val element = node as? Element ?: return
    when (val tag = element.tagName) {
      "c" -> out.append(code(element.textContent))
      "see", "seealso" -> out.append(reference(element))
      "paramref", "typeparamref" -> out.append(code(element.getAttribute("name")))
      "br" -> out.append("<br>")
      "inheritdoc" -> out.append(DocumentationMarkup.GRAYED_START)
        .append(StringUtil.escapeXmlEntities(DotnetBundle.message("doc.inheritdoc")))
        .append(DocumentationMarkup.GRAYED_END)
      "a" -> link(element.getAttribute("href"), element, out)
      in STYLE_TAGS -> {
        out.append('<').append(tag).append('>')
        element.childNodes.asList().forEach { inline(it, out) }
        out.append("</").append(tag).append('>')
      }
      in BLOCK_TAGS -> {
        out.append(' ')
        element.childNodes.asList().forEach { inline(it, out) }
        out.append(' ')
      }
      else -> element.childNodes.asList().forEach { inline(it, out) }
    }
  }

  private fun reference(element: Element): String {
    val text = element.textContent.trim()
    return when {
      element.hasAttribute("href") -> StringBuilder().also { link(element.getAttribute("href"), element, it) }.toString()
      element.hasAttribute("langword") -> code(element.getAttribute("langword"))
      text.isNotEmpty() -> code(text)
      element.hasAttribute("cref") -> code(crefText(element.getAttribute("cref")))
      else -> ""
    }
  }

  private fun link(href: String, element: Element, out: StringBuilder) {
    val text = element.textContent.trim().ifEmpty { href }
    if (!href.startsWith("http://") && !href.startsWith("https://")) {
      out.append(StringUtil.escapeXmlEntities(text))
      return
    }
    out.append("<a href=\"").append(StringUtil.escapeXmlEntities(href)).append("\">")
      .append(StringUtil.escapeXmlEntities(text)).append("</a>")
  }

  private fun list(element: Element, out: StringBuilder) {
    val type = element.getAttribute("type")
    val rows = element.childNodes.asList().filterIsInstance<Element>().filter { it.tagName == "item" || it.tagName == "listheader" }
    if (type == "table") {
      out.append("<table>")
      for (row in rows) {
        val cell = if (row.tagName == "listheader") "th" else "td"
        out.append("<tr>")
        val parts = row.childNodes.asList().filterIsInstance<Element>().filter { it.tagName == "term" || it.tagName == "description" }
        for (part in parts.ifEmpty { listOf(row) }) out.append("<$cell>").append(inlineContent(part)).append("</$cell>")
        out.append("</tr>")
      }
      out.append("</table>")
      return
    }
    val tag = if (type == "number") "ol" else "ul"
    out.append("<$tag>")
    for (row in rows) {
      val term = row.childNodes.asList().filterIsInstance<Element>().firstOrNull { it.tagName == "term" }
      val description = row.childNodes.asList().filterIsInstance<Element>().firstOrNull { it.tagName == "description" }
      out.append("<li>")
      when {
        term != null && description != null -> out.append("<b>").append(inlineContent(term)).append("</b> – ").append(inlineContent(description))
        term != null -> out.append("<b>").append(inlineContent(term)).append("</b>")
        description != null -> out.append(inlineContent(description))
        else -> out.append(inlineContent(row))
      }
      out.append("</li>")
    }
    out.append("</$tag>")
  }

  private fun code(text: String): String = "<code>" + StringUtil.escapeXmlEntities(text) + "</code>"

  private fun parse(xml: String): Element? = try {
    val factory = DocumentBuilderFactory.newInstance()
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
    factory.isExpandEntityReferences = false
    factory.isXIncludeAware = false
    val builder = factory.newDocumentBuilder()
    builder.setErrorHandler(object : ErrorHandler {
      override fun warning(exception: SAXParseException) = Unit
      override fun error(exception: SAXParseException) = throw exception
      override fun fatalError(exception: SAXParseException) = throw exception
    })
    builder.parse(InputSource(StringReader("<doc>" + looseXml(xml) + "</doc>"))).documentElement
  }
  catch (_: Exception) {
    null
  }

  /**
   * Escapes a `&` that does not start an XML entity, and a `<` that does not start a documentation tag.
   * Comments often have both, for example `Task<bool>` or `a && b`.
   */
  private fun looseXml(xml: String): String = buildString {
    for (index in xml.indices) {
      val char = xml[index]
      when {
        char == '&' && !ENTITY.matcher(xml).region(index, xml.length).lookingAt() -> append("&amp;")
        char == '<' && !startsKnownTag(xml, index) -> append("&lt;")
        else -> append(char)
      }
    }
  }

  private fun startsKnownTag(xml: String, index: Int): Boolean {
    val matcher = TAG_START.matcher(xml).region(index, xml.length)
    return matcher.lookingAt() && (matcher.group(1) == null || matcher.group(1) in KNOWN_TAGS)
  }

  private fun plainText(xml: String): String {
    val text = xml.replace(Regex("<[^>]*>"), " ").replace(Regex("\\s+"), " ").trim()
    return "<p>" + StringUtil.escapeXmlEntities(StringUtil.unescapeXmlEntities(text)) + "</p>"
  }

  private fun splitTopLevel(name: String): List<String> {
    val result = mutableListOf<String>()
    var depth = 0
    var start = 0
    for ((index, char) in name.withIndex()) {
      when (char) {
        '{', '<' -> depth++
        '}', '>' -> depth--
        '.' -> if (depth == 0) {
          result.add(name.substring(start, index))
          start = index + 1
        }
      }
    }
    result.add(name.substring(start))
    return result.filter { it.isNotEmpty() }
  }

  private fun lines(text: CharSequence): List<TextRange> {
    val result = mutableListOf<TextRange>()
    var start = 0
    for (index in 0..text.length) {
      if (index == text.length || text[index] == '\n') {
        val end = if (index > start && text[index - 1] == '\r') index - 1 else index
        result.add(TextRange(start, end))
        start = index + 1
      }
    }
    return result
  }

  /** The offset of `///` on [line], or -1 when the line is not a documentation comment line. */
  private fun docStart(text: CharSequence, line: TextRange): Int {
    var index = line.startOffset
    while (index < line.endOffset && (text[index] == ' ' || text[index] == '\t')) index++
    val isDoc = index + 3 <= line.endOffset && text[index] == '/' && text[index + 1] == '/' && text[index + 2] == '/' &&
                (index + 3 == line.endOffset || text[index + 3] != '/')
    return if (isDoc) index else -1
  }

  private fun trimmedEnd(text: CharSequence, line: TextRange): Int {
    var end = line.endOffset
    while (end > line.startOffset && text[end - 1].isWhitespace()) end--
    return end
  }

  private fun owner(text: CharSequence, lines: List<TextRange>, from: Int): TextRange? {
    for (index in from until lines.size) {
      val line = lines[index]
      var start = line.startOffset
      while (start < line.endOffset && text[start].isWhitespace()) start++
      val end = trimmedEnd(text, line)
      if (start >= end) continue
      if (text[start] == '[') continue
      return TextRange(start, end)
    }
    return null
  }

  private fun org.w3c.dom.NodeList.asList(): List<Node> = (0 until length).map(::item)
}
