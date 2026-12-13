package dev.restudio.data.admin

import dev.restudio.data.api.DataNode
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.JdbcSession
import java.math.BigDecimal
import java.sql.Types

/** How the value search compares a cell with the value. */
enum class SearchMode { CONTAINS, EXACT, NUMBER }

/** The columns that the value search reads. */
enum class ColumnFilter { TEXT, NUMBER, ALL }

/** The kind of a column for the value search. A binary column is never read. */
enum class ColumnClass { TEXT, NUMBER, OTHER, BINARY }

/** One column of a table for the value search. */
data class SearchColumn(val name: String, val type: Int)

/** One row that has the value. [where] is the filter of the data editor that shows the row. */
data class SearchHit(val table: DataNode, val columns: List<String>, val value: String, val where: String)

/** The query of one table, with the bind values of its `?` marks in order. */
data class SearchQuery(val sql: String, val parameters: List<Any>, val columns: List<String>)

/**
 * Finds a value in all the tables of a schema. The SQL builders are pure, so the unit tests check them. [search] runs
 * one table; the dialog calls it for each table, so the session is free between two tables.
 */
object ValueSearch {
  fun columnClass(type: Int): ColumnClass = when (type) {
    Types.CHAR, Types.VARCHAR, Types.LONGVARCHAR, Types.NCHAR, Types.NVARCHAR, Types.LONGNVARCHAR, Types.CLOB, Types.NCLOB -> ColumnClass.TEXT
    Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT, Types.DECIMAL, Types.NUMERIC, Types.REAL, Types.FLOAT, Types.DOUBLE -> ColumnClass.NUMBER
    Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> ColumnClass.BINARY
    else -> ColumnClass.OTHER
  }

  /**
   * The query that finds [value] in [columns] of the table [qualified]. Gives null when no column fits [mode] and
   * [filter], or when a [SearchMode.NUMBER] value is not a number.
   */
  fun query(dialect: JdbcDialect, qualified: String, columns: List<SearchColumn>, value: String, mode: SearchMode, filter: ColumnFilter, limit: Int): SearchQuery? {
    val style = AdminSql.style(dialect)
    val number = if (mode == SearchMode.NUMBER) value.trim().toBigDecimalOrNull() ?: return null else null
    val conditions = mutableListOf<String>()
    val parameters = mutableListOf<Any>()
    val used = mutableListOf<String>()
    for (column in columns) {
      val kind = columnClass(column.type)
      if (kind == ColumnClass.BINARY) continue
      val name = style.name(column.name)
      val text = if (kind == ColumnClass.TEXT) name else castText(dialect, name)
      when (mode) {
        SearchMode.NUMBER -> when {
          kind == ColumnClass.NUMBER && filter != ColumnFilter.TEXT -> {
            conditions += "$name = ?"
            parameters += number!!
          }
          kind == ColumnClass.TEXT && filter != ColumnFilter.NUMBER || kind == ColumnClass.OTHER && filter == ColumnFilter.ALL -> {
            conditions += "$text = ?"
            parameters += value.trim()
          }
          else -> continue
        }
        SearchMode.CONTAINS, SearchMode.EXACT -> {
          val fits = when (filter) {
            ColumnFilter.TEXT -> kind == ColumnClass.TEXT
            ColumnFilter.NUMBER -> kind == ColumnClass.NUMBER
            ColumnFilter.ALL -> true
          }
          if (!fits) continue
          if (mode == SearchMode.CONTAINS) {
            conditions += "LOWER($text) LIKE ? ESCAPE '!'"
            parameters += "%" + escapeLike(value.lowercase()) + "%"
          }
          else {
            conditions += "$text = ?"
            parameters += value
          }
        }
      }
      used += column.name
    }
    if (conditions.isEmpty()) return null
    val where = conditions.joinToString(" OR ")
    val sql = when (dialect) {
      JdbcDialect.ORACLE -> "SELECT * FROM $qualified WHERE $where FETCH FIRST $limit ROWS ONLY"
      JdbcDialect.SQLSERVER -> "SELECT TOP $limit * FROM $qualified WHERE $where"
      else -> "SELECT * FROM $qualified WHERE $where LIMIT $limit"
    }
    return SearchQuery(sql, parameters, used)
  }

  /** The text of a column of another type, for the compare with a text. */
  fun castText(dialect: JdbcDialect, name: String): String = when (dialect) {
    JdbcDialect.POSTGRESQL -> "CAST($name AS text)"
    JdbcDialect.MYSQL -> "CAST($name AS CHAR)"
    JdbcDialect.SQLITE -> "CAST($name AS TEXT)"
    JdbcDialect.ORACLE -> "TO_CHAR($name)"
    JdbcDialect.SQLSERVER -> "CAST($name AS NVARCHAR(MAX))"
  }

  /** Escapes the `LIKE` wildcards with `!`. SQL Server also treats `[` as a wildcard. */
  fun escapeLike(text: String): String = buildString {
    for (c in text) {
      if (c == '!' || c == '%' || c == '_' || c == '[') append('!')
      append(c)
    }
  }

  /** True when the cell [cell] has [value] for [mode]. */
  fun matches(cell: String?, value: String, mode: SearchMode): Boolean {
    if (cell == null) return false
    return when (mode) {
      SearchMode.CONTAINS -> cell.contains(value, ignoreCase = true)
      SearchMode.EXACT -> cell == value
      SearchMode.NUMBER -> {
        val number = value.trim().toBigDecimalOrNull()
        val other = cell.trim().toBigDecimalOrNull()
        if (number != null && other != null) number.compareTo(other) == 0 else cell.trim() == value.trim()
      }
    }
  }

  /**
   * The filter of the data editor for one found row: the primary key columns, or else the found column with its
   * value.
   */
  fun rowWhere(dialect: JdbcDialect, keys: List<String>, row: Map<String, String?>, found: String): String {
    val style = AdminSql.style(dialect)
    val columns = keys.filter { it in row }.ifEmpty { listOf(found) }
    return columns.joinToString(" AND ") { style.equalTo(it, row[it]) }
  }

  /**
   * Finds [value] in the table [table] of [schema]. Gives at most [limit] rows. A table without a fitting column gives
   * no rows and runs no query.
   */
  fun search(session: JdbcSession, schema: SchemaRef, table: String, value: String, mode: SearchMode, filter: ColumnFilter, limit: Int): List<SearchHit> {
    val dialect = session.dialect
    val meta = session.connection.metaData
    val catalog = schema.catalog ?: if (dialect == JdbcDialect.SQLSERVER) session.connection.catalog else null
    val columns = meta.getColumns(catalog, schema.schema, table, "%").use { rows ->
      buildList { while (rows.next()) add(SearchColumn(rows.getString("COLUMN_NAME"), rows.getInt("DATA_TYPE"))) }
    }
    val keys = runCatching {
      meta.getPrimaryKeys(catalog, schema.schema, table).use { rows ->
        buildList { while (rows.next()) add(rows.getShort("KEY_SEQ") to rows.getString("COLUMN_NAME")) }
      }.sortedBy { it.first }.map { it.second }
    }.getOrDefault(emptyList())
    val style = AdminSql.style(dialect)
    val qualified = when (dialect) {
      JdbcDialect.SQLITE -> style.name(table)
      JdbcDialect.MYSQL -> style.name(schema.name) + "." + style.name(table)
      else -> style.name(schema.schema ?: schema.name) + "." + style.name(table)
    }
    val query = query(dialect, qualified, columns, value, mode, filter, limit) ?: return emptyList()
    val node = AdminData(session).tableNode(schema, table)
    return session.connection.prepareStatement(query.sql).use { statement ->
      query.parameters.forEachIndexed { index, parameter ->
        when (parameter) {
          is BigDecimal -> statement.setBigDecimal(index + 1, parameter)
          else -> statement.setString(index + 1, parameter.toString())
        }
      }
      statement.executeQuery().use { rows ->
        val count = rows.metaData.columnCount
        val names = (1..count).map { rows.metaData.getColumnLabel(it) }
        buildList {
          while (rows.next()) {
            val row = names.mapIndexed { i, name -> name to rows.getString(i + 1) }.toMap()
            // The database found the row. The check here tells which columns have the value.
            val found = query.columns.filter { matches(row[it], value, mode) }.ifEmpty { listOf(query.columns.first()) }
            val shown = row[found.first()].orEmpty().let { if (it.length > MAX_SHOWN) it.take(MAX_SHOWN) + "…" else it }
            add(SearchHit(node, found, shown, rowWhere(dialect, keys, row, found.first())))
          }
        }
      }
    }
  }

  private const val MAX_SHOWN = 200
}
