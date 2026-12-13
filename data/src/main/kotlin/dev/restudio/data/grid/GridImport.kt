package dev.restudio.data.grid

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import dev.restudio.data.DataBundle
import dev.restudio.data.types.ColumnType
import dev.restudio.data.types.ValueCheck

/**
 * Reads rows from a CSV or JSON file or from the clipboard, for the import into a table and for the paste of rows.
 *
 * The first CSV line is the header. A JSON file is an array of objects; the keys of the objects are the columns. [XlsxReader] reads an Excel file.
 */
object GridImport {
  /** The header and the rows of a file. A null cell is the database null. */
  data class Data(val columns: List<String>, val rows: List<List<String?>>)

  /**
   * Reads CSV text (RFC 4180). The separator is the one of `,`, `;` and tab that the first line has most. An empty
   * cell without quotes is null; `""` is an empty text.
   */
  fun csv(text: String, separator: Char = separator(text)): Data {
    val lines = records(text, separator)
    if (lines.isEmpty()) return Data(emptyList(), emptyList())
    val columns = lines[0].map { it.orEmpty().trim() }
    return Data(columns, lines.drop(1).map { row -> List(columns.size) { row.getOrNull(it) } })
  }

  /** The rows of tab-separated text, for example cells that Excel or the grid copied. No header. */
  fun tabbed(text: String): List<List<String?>> = records(text.trimEnd('\n', '\r'), '\t')

  fun separator(text: String): Char {
    val first = text.lineSequence().firstOrNull().orEmpty()
    return listOf(',', ';', '\t').maxBy { c -> first.count { it == c } }
  }

  private fun records(text: String, separator: Char): List<List<String?>> {
    val records = mutableListOf<List<String?>>()
    var record = mutableListOf<String?>()
    val cell = StringBuilder()
    var quoted = false
    var wasQuoted = false
    var i = 0
    fun endCell() {
      record += if (cell.isEmpty() && !wasQuoted) null else cell.toString()
      cell.setLength(0)
      wasQuoted = false
    }
    fun endRecord() {
      endCell()
      // A blank line is no record.
      if (record.size > 1 || record[0] != null) records += record
      record = mutableListOf()
    }
    while (i < text.length) {
      val c = text[i]
      when {
        quoted && c == '"' && text.getOrNull(i + 1) == '"' -> { cell.append('"'); i++ }
        quoted && c == '"' -> quoted = false
        quoted -> cell.append(c)
        c == '"' && cell.isEmpty() -> { quoted = true; wasQuoted = true }
        c == separator -> endCell()
        c == '\r' && text.getOrNull(i + 1) == '\n' -> { endRecord(); i++ }
        c == '\n' || c == '\r' -> endRecord()
        else -> cell.append(c)
      }
      i++
    }
    if (cell.isNotEmpty() || wasQuoted || record.isNotEmpty()) endRecord()
    return records
  }

  /** Reads a JSON array of objects. A nested object or array is a JSON text. */
  fun json(text: String): Data {
    val array = JsonParser.parseString(text).asJsonArray
    val columns = LinkedHashSet<String>()
    val objects = array.map { it.asJsonObject }
    objects.forEach { columns += it.keySet() }
    val list = columns.toList()
    return Data(list, objects.map { obj -> list.map { column -> obj.get(column)?.let(::cell) } })
  }

  private fun cell(element: JsonElement): String? = when {
    element.isJsonNull -> null
    element.isJsonPrimitive -> element.asJsonPrimitive.asString
    else -> element.toString()
  }

  /**
   * Maps the file columns to the table columns by name, without case. Gives the table column for each file column, or
   * null when the table has no such column.
   */
  fun mapping(fileColumns: List<String>, tableColumns: List<String>): List<String?> =
    fileColumns.map { name -> tableColumns.firstOrNull { it == name } ?: tableColumns.firstOrNull { it.equals(name, ignoreCase = true) } }

  /** The rows as the values of an insert: only the mapped columns. */
  fun inserts(data: Data, mapping: List<String?>): List<Map<String, String?>> = data.rows.map { row ->
    buildMap { mapping.forEachIndexed { i, column -> if (column != null) put(column, row.getOrNull(i)) } }
  }

  /**
   * The messages for the columns that the import must set and does not, and for the values that do not fit the [types] of
   * their columns. All the rows have the same columns. The first row of the data has the number 1.
   */
  fun errors(rows: List<Map<String, String?>>, types: Map<String, ColumnType>): List<String> {
    val mapped = rows.firstOrNull()?.keys ?: return emptyList()
    val missing = types.filterKeys { it !in mapped }.mapNotNull { (column, type) -> ValueCheck.missing(type)?.let { DataBundle.message("type.error.column", column, it) } }
    return missing + rows.flatMapIndexed { i, row ->
      row.mapNotNull { (column, value) -> ValueCheck.error(types[column], value)?.let { DataBundle.message("type.error.cell", column, i + 1, it) } }
    }
  }
}
