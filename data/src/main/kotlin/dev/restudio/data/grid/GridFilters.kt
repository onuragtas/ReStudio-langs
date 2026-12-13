package dev.restudio.data.grid

import dev.restudio.data.api.SqlStyle

/** The comparisons of a filter from a cell and of a color rule. */
enum class Comparison(val key: String) {
  EQUAL("grid.compare.equal"),
  NOT_EQUAL("grid.compare.not.equal"),
  GREATER("grid.compare.greater"),
  LESS("grid.compare.less"),
  CONTAINS("grid.compare.contains"),
  REGEX("grid.compare.regex"),
  IS_NULL("grid.compare.null"),
  NOT_NULL("grid.compare.not.null");

  /**
   * True when [cell] passes the comparison with [value]. GREATER and LESS compare numbers when both texts are
   * numbers, and texts otherwise. A null cell passes only IS_NULL and NOT_EQUAL to a value.
   */
  fun test(cell: String?, value: String?): Boolean = when (this) {
    IS_NULL -> cell == null
    NOT_NULL -> cell != null
    EQUAL -> cell == value
    NOT_EQUAL -> cell != value
    CONTAINS -> cell != null && value != null && cell.contains(value, ignoreCase = true)
    REGEX -> cell != null && value != null && runCatching { Regex(value).containsMatchIn(cell) }.getOrDefault(false)
    GREATER -> compare(cell, value)?.let { it > 0 } == true
    LESS -> compare(cell, value)?.let { it < 0 } == true
  }

  private fun compare(cell: String?, value: String?): Int? {
    if (cell == null || value == null) return null
    val a = cell.trim().toBigDecimalOrNull()
    val b = value.trim().toBigDecimalOrNull()
    return if (a != null && b != null) a.compareTo(b) else cell.compareTo(value)
  }

  /** The SQL condition on [column], with [style] for the name and the value. */
  fun sql(style: SqlStyle, column: String, value: String?): String {
    val name = style.name(column)
    return when (this) {
      IS_NULL -> "$name IS NULL"
      NOT_NULL -> "$name IS NOT NULL"
      EQUAL -> if (value == null) "$name IS NULL" else "$name = ${style.literal(value)}"
      NOT_EQUAL -> if (value == null) "$name IS NOT NULL" else "($name <> ${style.literal(value)} OR $name IS NULL)"
      GREATER -> "$name > ${style.literal(value)}"
      LESS -> "$name < ${style.literal(value)}"
      CONTAINS -> "$name LIKE ${style.literal("%${value.orEmpty()}%")}"
      // A regular expression has no common SQL form, so the server filter uses LIKE.
      REGEX -> "$name LIKE ${style.literal("%${value.orEmpty()}%")}"
    }
  }
}

/** One condition of the filter of the shown rows: the cells of [column] pass [comparison] with [value]. */
data class CellFilter(val column: String, val comparison: Comparison, val value: String?)

/** The SQL filter text of the data editor. */
object SqlFilters {
  /** Adds [condition] to the filter [where] with AND. */
  fun and(where: String, condition: String): String = if (where.isBlank()) condition else "(${where.trim()}) AND $condition"

  /**
   * The condition that keeps the rows with one of [values] in [column]. A null in [values] keeps the null cells too.
   * No values keep no rows.
   */
  fun oneOf(style: SqlStyle, column: String, values: Collection<String?>): String {
    val name = style.name(column)
    val texts = values.filterNotNull()
    val parts = buildList {
      if (texts.size == 1) add("$name = ${style.literal(texts[0])}")
      else if (texts.isNotEmpty()) add("$name IN (${texts.joinToString(", ") { style.literal(it) }})")
      if (null in values) add("$name IS NULL")
    }
    return when (parts.size) {
      0 -> "1 = 0"
      1 -> parts[0]
      else -> "(${parts.joinToString(" OR ")})"
    }
  }
}

/**
 * A rule of the row colors: a row with a cell of [column] that passes [comparison] with [value] gets the color
 * [rgb]. An empty [column] tests all cells of the row.
 */
data class ColorRule(val column: String, val comparison: Comparison, val value: String?, val rgb: Int) {
  fun matches(columns: List<String>, row: List<String?>): Boolean {
    if (column.isEmpty()) return row.any { comparison.test(it, value) }
    val index = columns.indexOf(column)
    return index >= 0 && comparison.test(row.getOrNull(index), value)
  }
}

/** The ORDER BY text of the data editor. */
object SqlOrder {
  private val NULLS = Regex("""\s+NULLS\s+(FIRST|LAST)$""", RegexOption.IGNORE_CASE)
  private val DIRECTION = Regex("""\s+(ASC|DESC)$""", RegexOption.IGNORE_CASE)

  /**
   * The direction of [column] in [orderBy]: true for ascending, false for descending, null when the text does not
   * sort by the column. The text can name the column with the quotes of [style] or, without quotes, in any case.
   */
  fun direction(orderBy: String, column: String, style: SqlStyle?): Boolean? {
    val quoted = style?.name(column)
    for (term in terms(orderBy)) {
      var expression = term.replace(NULLS, "")
      val match = DIRECTION.find(expression)
      val ascending = match?.groupValues?.get(1)?.equals("ASC", ignoreCase = true) ?: true
      if (match != null) expression = expression.substring(0, match.range.first)
      expression = expression.trim()
      if (expression == quoted || expression.equals(column, ignoreCase = true)) return ascending
    }
    return null
  }

  /** The terms of [orderBy], split at the commas that are not in quotes or in parentheses. */
  fun terms(orderBy: String): List<String> {
    val result = ArrayList<String>()
    val current = StringBuilder()
    var depth = 0
    var close: Char? = null
    for (c in orderBy) {
      when {
        close != null -> if (c == close) close = null
        c == '"' || c == '\'' || c == '`' -> close = c
        c == '[' -> close = ']'
        c == '(' -> depth++
        c == ')' -> depth--
        c == ',' && depth == 0 -> {
          result += current.toString().trim()
          current.clear()
          continue
        }
      }
      current.append(c)
    }
    result += current.toString().trim()
    return result.filter { it.isNotEmpty() }
  }
}
