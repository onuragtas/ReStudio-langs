package dev.restudio.data.api

/**
 * How a SQL session writes names and texts. The data grid uses it for the SQL preview, the filters and the generated
 * statements.
 */
data class SqlStyle(
  /** The quote of a name, for example `"` or a backtick. */
  val quote: String = "\"",
  /** True when a backslash in a text literal is an escape, as in MySQL and MariaDB. */
  val backslashEscapes: Boolean = false,
) {
  /** The quoted name. A quote in the name is doubled. */
  fun name(name: String): String {
    val close = if (quote == "[") "]" else quote
    return quote + name.replace(close, close + close) + close
  }

  /** The SQL literal of [value]. A null is `NULL`. A text is always quoted; the database converts it to the column type. */
  fun literal(value: String?): String {
    if (value == null) return "NULL"
    var text = value.replace("'", "''")
    if (backslashEscapes) text = text.replace("\\", "\\\\")
    return "'$text'"
  }

  /** The condition `name = value`, or `name IS NULL` for a null. */
  fun equalTo(column: String, value: String?): String =
    if (value == null) "${name(column)} IS NULL" else "${name(column)} = ${literal(value)}"
}

/**
 * A foreign key: the columns [fromColumns] of the table [from] point to the columns [toColumns] of the table [to].
 * [from] and [to] are table nodes, so the data editor can open them. [virtual] is true for a key that the user
 * defined and the database does not have.
 */
data class Relation(
  val name: String,
  val from: DataNode,
  val fromColumns: List<String>,
  val to: DataNode,
  val toColumns: List<String>,
  val virtual: Boolean = false,
)
