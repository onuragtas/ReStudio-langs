package dev.restudio.data.types

/** The text form of an array of PostgreSQL: `{1,2,NULL,"a b"}`. An array can hold arrays. */
object ArrayText {
  private val BOUNDS = Regex("""^(?:\[[+-]?\d+(?::[+-]?\d+)?])+\s*=\s*""")
  private const val SPECIAL = "{},\"\\"

  /** The elements of an array without arrays in it, or null when the [text] is another array or no array. A null element is a database null. */
  fun flat(text: String): List<String?>? {
    if (BOUNDS.containsMatchIn(text.trim())) return null
    val elements = parse(text) ?: return null
    return if (elements.any { it is List<*> }) null else elements.map { it as String? }
  }

  /** The elements of the array and of the arrays in it, or null when the [text] is no array. */
  fun leaves(text: String): List<String?>? {
    fun walk(list: List<*>): List<String?> = list.flatMap { if (it is List<*>) walk(it) else listOf(it as String?) }
    return parse(text)?.let(::walk)
  }

  /** The text of an array with [elements]. PostgreSQL quotes the same elements, so an unchanged array keeps its text. */
  fun format(elements: List<String?>): String = elements.joinToString(",", "{", "}") { element ->
    when {
      element == null -> "NULL"
      element.isEmpty() || element.equals("null", ignoreCase = true) || element.any { it in SPECIAL || it.isWhitespace() } ->
        "\"" + element.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
      else -> element
    }
  }

  private fun parse(text: String): List<Any?>? {
    val body = text.trim().replaceFirst(BOUNDS, "")
    val parser = Parser(body)
    return parser.array()?.takeIf { parser.position == body.length }
  }

  private class Parser(private val text: String) {
    var position = 0

    private fun skipSpaces() {
      while (position < text.length && text[position].isWhitespace()) position++
    }

    private fun take(char: Char): Boolean {
      skipSpaces()
      return (text.getOrNull(position) == char).also { if (it) position++ }
    }

    /** Reads an array, or gives null for a syntax error. */
    fun array(): List<Any?>? {
      if (!take('{')) return null
      val result = mutableListOf<Any?>()
      if (take('}')) return result
      do {
        skipSpaces()
        result += when (text.getOrNull(position)) {
          '{' -> array() ?: return null
          '"' -> quoted() ?: return null
          else -> plain().let { (element, good) -> if (good) element else return null }
        }
      }
      while (take(','))
      return if (take('}')) result else null
    }

    private fun quoted(): String? {
      val result = StringBuilder()
      position++
      while (position < text.length) {
        when (val char = text[position++]) {
          '"' -> return result.toString()
          '\\' -> result.append(text.getOrNull(position++) ?: return null)
          else -> result.append(char)
        }
      }
      return null
    }

    /** An element without quotes, and false when it is not valid. The word NULL is the database null. */
    private fun plain(): Pair<String?, Boolean> {
      val result = StringBuilder()
      var escaped = false
      while (position < text.length && text[position] !in ",}") {
        when (val char = text[position++]) {
          '{', '"' -> return null to false
          '\\' -> {
            escaped = true
            result.append(text.getOrNull(position++) ?: return null to false)
          }
          else -> result.append(char)
        }
      }
      val element = result.trimEnd().toString()
      return if (!escaped && element.equals("null", ignoreCase = true)) null to true else element to element.isNotEmpty()
    }
  }
}
