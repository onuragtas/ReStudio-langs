package dev.restudio.data.grid

import dev.restudio.data.api.RowEdit
import dev.restudio.data.api.SqlStyle

/**
 * Writes SQL text for the data grid: the preview of the pending changes, the statements of selected rows and the
 * INSERT export. The values are literals, so the text runs in a console as it is.
 *
 * [table] is the qualified table name, quoted as the session gives it.
 */
class GridSql(private val style: SqlStyle, private val table: String) {
  /** The kinds of statements that the grid writes for selected rows. */
  enum class Kind { INSERT, UPDATE, DELETE, SELECT }

  /** The statements that a submit of [edits] runs, in the same order. Each statement ends with `;`. */
  fun script(edits: List<RowEdit>): List<String> = edits.map { edit ->
    when (edit) {
      is RowEdit.Update -> update(edit.changes, edit.key)
      is RowEdit.Delete -> delete(edit.key)
      is RowEdit.Insert -> insert(edit.values)
    }
  }

  fun insert(values: Map<String, String?>): String {
    if (values.isEmpty()) return "INSERT INTO $table DEFAULT VALUES;"
    return "INSERT INTO $table (${values.keys.joinToString(", ") { style.name(it) }}) VALUES (${values.values.joinToString(", ") { style.literal(it) }});"
  }

  fun update(changes: Map<String, String?>, key: Map<String, String?>): String =
    "UPDATE $table SET ${changes.entries.joinToString(", ") { "${style.name(it.key)} = ${style.literal(it.value)}" }} WHERE ${where(key)};"

  fun delete(key: Map<String, String?>): String = "DELETE FROM $table WHERE ${where(key)};"

  fun select(key: Map<String, String?>): String = "SELECT * FROM $table WHERE ${where(key)};"

  /**
   * The statements of [kind] for [rows]. A row maps each column to its value. [keyColumns] identify a row for UPDATE,
   * DELETE and SELECT. Without key columns, all columns identify the row. UPDATE sets the columns that are not keys.
   */
  fun forRows(kind: Kind, rows: List<Map<String, String?>>, keyColumns: List<String>): List<String> = rows.map { row ->
    val keys = keyColumns.filter { it in row }.ifEmpty { row.keys.toList() }
    val key = keys.associateWith { row[it] }
    when (kind) {
      Kind.INSERT -> insert(row)
      Kind.UPDATE -> update(row.filterKeys { it !in keys }.ifEmpty { row }, key)
      Kind.DELETE -> delete(key)
      Kind.SELECT -> select(key)
    }
  }

  /** The conditions of [key], joined with AND. A null value gives `IS NULL`. */
  fun where(key: Map<String, String?>): String = key.entries.joinToString(" AND ") { style.equalTo(it.key, it.value) }
}
