package dev.restudio.php.include

/**
 * The text of a PHP file for the language server, with the declarations of the variables from the includers.
 *
 * Phpactor and Intelephense read each file alone. They report `$app` in an included file as undefined and do not know its type.
 * [add] puts `$app = new \Slim\Slim();` at the end of one line, so the line numbers do not change. The file on the disk
 * and the editor do not change.
 *
 * The declarations are at [line], from [column], with [length] characters. [places] has the variables in the
 * declarations. [unplaced] has the variables that got no declaration, because the file has no line for it. The caller removes
 * the problems of these variables.
 */
class IncludedDeclarations private constructor(
  val text: String,
  val line: Int,
  val column: Int,
  val length: Int,
  private val places: List<Place>,
  val unplaced: Set<String>,
) {
  private class Place(val from: Int, val to: Int, val variable: IncludedVariable)

  val inserted: String get() = if (length == 0) "" else offset().let { text.substring(it, it + length) }

  private fun offset(): Int = (0 until line).fold(0) { at, _ -> text.indexOf('\n', at) + 1 } + column

  /** `true` when the position is in the declarations, not at their start. */
  fun contains(line: Int, character: Int): Boolean = length > 0 && line == this.line && character > column && character <= column + length

  /** `true` when a range that starts at the position is in the declarations. */
  fun startsIn(line: Int, character: Int): Boolean = length > 0 && line == this.line && character >= column && character < column + length

  /** The character in the file of the user for [character] in [text]. */
  fun original(line: Int, character: Int): Int = when {
    length == 0 || line != this.line || character <= column -> character
    character <= column + length -> column
    else -> character - length
  }

  /** The variable whose declaration has the position, or `null`. */
  fun variableAt(line: Int, character: Int): IncludedVariable? =
    if (line != this.line) null else places.firstOrNull { character >= it.from && character < it.to }?.variable

  companion object {
    /** Adds the declarations of the variables of [scope] that the file [text] uses and does not define first. */
    fun add(text: String, scope: IncludedScope): IncludedDeclarations {
      val none = IncludedDeclarations(text, 0, 0, 0, emptyList(), emptySet())
      if (scope.variables.isEmpty() && scope.dynamicSource == null) return none
      val script = PhpScript.parse(text)
      val top = script.top
      val firstUse = LinkedHashMap<String, Int>()
      for ((name, offset) in top.uses) firstUse.merge(name, offset, ::minOf)
      val defined = top.definitions.groupBy({ it.name }, { it.offset }).mapValues { it.value.min() }
      val needed = firstUse.entries.filter { (name, offset) -> name !in SUPER_GLOBALS && (defined[name] ?: Int.MAX_VALUE) > offset }
        .mapNotNull { (name, _) ->
          scope.variables[name] ?: scope.dynamicSource?.takeIf { name != "this" }?.copy(name = name, declaration = "/** @var mixed \$$name */ \$$name = null;")
        }
        // The last declaration of a variable must be its own one: the server goes to the last one.
        .sortedByDescending { it.declaresOthers }
      if (needed.isEmpty()) return none
      val place = place(text, script, needed.minOf { firstUse.getValue(it.name) })
        ?: return IncludedDeclarations(text, 0, 0, 0, emptyList(), needed.mapTo(HashSet()) { it.name })
      val (offset, inHtml) = place
      val lineStart = text.lastIndexOf('\n', offset - 1) + 1
      val column = offset - lineStart
      val places = mutableListOf<Place>()
      val inserted = buildString {
        append(if (inHtml) "<?php" else "")
        for (variable in needed) {
          val from = column + length + 1
          append(' ').append(variable.declaration)
          places += Place(from, column + length, variable)
        }
        if (inHtml) append(" ?>")
      }
      return IncludedDeclarations(
        text.substring(0, offset) + inserted + text.substring(offset), text.substring(0, offset).count { it == '\n' }, column, inserted.length, places, emptySet(),
      )
    }

    /**
     * Finds the end of a line before [limit] where a statement can start. The place must be after the `declare` and the `namespace`
     * statements. The second value is `true` in the text outside the PHP tags.
     */
    private fun place(text: String, script: PhpScript, limit: Int): Pair<Int, Boolean>? {
      var depth = 0
      for (token in script.tokens) {
        if (token.start >= limit) return null
        if (token.kind == PhpTokenKind.HTML && depth == 0 && script.headerEnd == 0) {
          val end = text.indexOf('\n', token.start)
          if (end in token.start until token.end) return (if (end > token.start && text[end - 1] == '\r') end - 1 else end) to true
        }
        if (token.kind == PhpTokenKind.OPERATOR) when (token.text) {
          "(", "[" -> depth++
          ")", "]" -> depth--
          "{" -> if (token.end != script.headerEnd) depth++
          "}" -> depth--
        }
        val statementEnd = token.kind == PhpTokenKind.OPEN_TAG && token.text.length == 5 ||
          depth == 0 && token.end >= script.headerEnd && (token.isOperator(";") || token.isOperator("{"))
        if (statementEnd && token.end >= script.headerEnd && restOfLineIsBlank(text, token.end) && text.indexOf('\n', token.end) in token.end until limit) return token.end to false
      }
      return null
    }

    private fun restOfLineIsBlank(text: String, from: Int): Boolean {
      var i = from
      while (i < text.length && text[i] != '\n') if (!text[i++].isWhitespace()) return false
      return true
    }

    private val SUPER_GLOBALS = setOf("GLOBALS", "_SERVER", "_GET", "_POST", "_FILES", "_COOKIE", "_SESSION", "_REQUEST", "_ENV", "argc", "argv")
  }
}
