package dev.restudio.data.schema

import dev.restudio.data.jdbc.UNLIMITED_SIZE
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.JdbcSession
import java.sql.DatabaseMetaData
import java.sql.ResultSet
import java.sql.Types

/**
 * Reads table definitions from the metadata of a JDBC session. The calls block, so do not call them on the EDT.
 *
 * MySQL and Oracle give the column types, the defaults and the comments better through their own catalog views, so the
 * reader asks these views too.
 */
class SchemaReader(private val session: JdbcSession) {
  private val dialect = session.dialect
  private val connection = session.connection
  private val meta = connection.metaData

  /** The qualifier of the tables below a tree node with [path]: the schema, the MySQL database, or null for SQLite. */
  fun qualifier(path: Map<String, String>): String? = when (dialect) {
    JdbcDialect.MYSQL -> path[JdbcSession.CATALOG] ?: connection.catalog
    JdbcDialect.SQLITE -> null
    else -> path[JdbcSession.SCHEMA] ?: connection.schema
  }

  private fun catalog(path: Map<String, String>): String? = when (dialect) {
    JdbcDialect.MYSQL -> qualifier(path)
    JdbcDialect.SQLSERVER -> path[JdbcSession.CATALOG] ?: connection.catalog
    else -> null
  }

  private fun schemaPattern(path: Map<String, String>): String? = if (dialect.hasSchemas) qualifier(path) else null

  /** The definition of the table of a tree node with [path]. The path holds the table name. */
  fun table(path: Map<String, String>): TableDef {
    val name = path.getValue(JdbcSession.TABLE)
    return read(path, listOf(name)).firstOrNull() ?: TableDef(name, qualifier(path))
  }

  /** The definitions of the first [max] tables below a schema or database node with [path]. Views are not included. */
  fun tables(path: Map<String, String>, max: Int = MAX_TABLES): List<TableDef> = read(path, tableNames(path).take(max))

  /** The names of the tables below a schema or database node with [path], in the order of their names. */
  fun tableNames(path: Map<String, String>): List<String> =
    meta.getTables(catalog(path), schemaPattern(path), "%", TABLE_TYPES).use { rows ->
      buildList { while (rows.next()) add(rows.getString("TABLE_NAME")) }
    }.filterNot { dialect == JdbcDialect.SQLITE && it.startsWith("sqlite_") }.sortedBy { it.lowercase() }

  private fun read(path: Map<String, String>, names: List<String>): List<TableDef> {
    if (names.isEmpty()) return emptyList()
    val catalog = catalog(path)
    val schema = schemaPattern(path)
    val qualifier = qualifier(path)
    val wanted = names.toSet()
    val columns = LinkedHashMap<String, MutableList<ColumnDef>>()
    names.forEach { columns[it] = mutableListOf() }
    val pattern = if (names.size == 1) names.single() else "%"
    meta.getColumns(catalog, schema, pattern, "%").use { rows ->
      while (rows.next()) {
        val table = rows.getString("TABLE_NAME")
        if (table !in wanted) continue
        columns.getValue(table) += column(rows)
      }
    }
    val extra = if (dialect == JdbcDialect.MYSQL || dialect == JdbcDialect.ORACLE) catalogColumns(qualifier, if (names.size == 1) names.single() else null) else emptyMap()
    val comments = tableComments(catalog, schema, qualifier, if (names.size == 1) names.single() else null)
    return names.map { name ->
      val keys = primaryKey(catalog, schema, name)
      val keyColumns = keys.map { it.second }.toSet()
      val defs = columns.getValue(name).map { column ->
        val fixed = extra[name to column.name]?.let { it(column) } ?: column
        fixed.copy(primaryKey = fixed.name in keyColumns)
      }
      val foreignKeys = foreignKeys(catalog, schema, name)
      val keyName = keys.firstOrNull()?.first
      TableDef(name, qualifier, defs, foreignKeys, indexes(catalog, schema, name, keyName, foreignKeys), comments[name], keyName)
    }
  }

  private fun column(rows: ResultSet): ColumnDef {
    var type = rows.getString("TYPE_NAME").orEmpty()
    var autoIncrement = rows.getString("IS_AUTOINCREMENT") == "YES"
    // The SQL Server driver gives an identity column as "int identity".
    if (dialect == JdbcDialect.SQLSERVER && type.endsWith(" identity")) {
      type = type.removeSuffix(" identity")
      autoIncrement = true
    }
    val size = rows.getInt("COLUMN_SIZE")
    val digits = rows.getInt("DECIMAL_DIGITS")
    val sqlType = rows.getInt("DATA_TYPE")
    type = when {
      // The driver also gives a size for a geometry and for a GUID, and the server does not read it there.
      dialect == JdbcDialect.SQLSERVER && sqlType in SIZED_TYPES && type.lowercase() !in SQLSERVER_SIZED -> type
      sqlType in SIZED_TYPES && dialect == JdbcDialect.SQLSERVER && size > SQLSERVER_MAX_SIZE -> "$type(max)"
      sqlType in SIZED_TYPES && size in 1 until UNLIMITED_SIZE && !type.contains('(') -> "$type($size)"
      sqlType in DECIMAL_TYPES && size in 1 until MAX_PRECISION && !type.contains('(') && !type.startsWith("serial") ->
        if (digits > 0) "$type($size,$digits)" else "$type($size)"
      else -> type
    }
    var default = rows.getString("COLUMN_DEF")?.trim()?.takeIf { it.isNotEmpty() }
    // A PostgreSQL serial column has a sequence default, which the serial type makes itself.
    if (dialect == JdbcDialect.POSTGRESQL && type.lowercase().endsWith("serial")) {
      default = null
      autoIncrement = false
    }
    if (dialect == JdbcDialect.SQLITE) autoIncrement = false
    if (default.equals("NULL", ignoreCase = true)) default = null
    return ColumnDef(
      name = rows.getString("COLUMN_NAME"),
      type = type,
      nullable = rows.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls,
      default = default,
      autoIncrement = autoIncrement,
      comment = rows.getString("REMARKS")?.takeIf { it.isNotEmpty() },
    )
  }

  /**
   * The exact column data of MySQL (type, default, auto increment, comment) and Oracle (comment), as changes of the
   * columns that the driver gave. The key is the table and the column.
   */
  private fun catalogColumns(qualifier: String?, table: String?): Map<Pair<String, String>, (ColumnDef) -> ColumnDef> {
    val result = HashMap<Pair<String, String>, (ColumnDef) -> ColumnDef>()
    val sql = when (dialect) {
      JdbcDialect.MYSQL -> "SELECT TABLE_NAME, COLUMN_NAME, COLUMN_TYPE, COLUMN_DEFAULT, EXTRA, COLUMN_COMMENT FROM information_schema.COLUMNS " +
                           "WHERE TABLE_SCHEMA = ?" + (if (table != null) " AND TABLE_NAME = ?" else "")
      else -> "SELECT TABLE_NAME, COLUMN_NAME, COMMENTS FROM all_col_comments WHERE OWNER = ?" + (if (table != null) " AND TABLE_NAME = ?" else "") +
              " AND COMMENTS IS NOT NULL"
    }
    runCatching {
      connection.prepareStatement(sql).use { statement ->
        statement.setString(1, qualifier)
        if (table != null) statement.setString(2, table)
        statement.executeQuery().use { rows ->
          while (rows.next()) {
            val key = rows.getString(1) to rows.getString(2)
            result[key] = if (dialect == JdbcDialect.MYSQL) {
              val type = rows.getString(3)
              val default = mysqlDefault(rows.getString(4), rows.getString(5).orEmpty())
              val extra = rows.getString(5).orEmpty().lowercase()
              val comment = rows.getString(6)?.takeIf { it.isNotEmpty() }
              mysqlColumn(type, default, "auto_increment" in extra, comment)
            }
            else {
              val comment = rows.getString(3)
              commentedColumn(comment)
            }
          }
        }
      }
    }
    return result
  }

  private fun mysqlColumn(type: String, default: String?, autoIncrement: Boolean, comment: String?): (ColumnDef) -> ColumnDef =
    { it.copy(type = type, default = default, autoIncrement = autoIncrement, comment = comment) }

  private fun commentedColumn(comment: String?): (ColumnDef) -> ColumnDef = { it.copy(comment = comment) }

  /**
   * The SQL text of a MySQL or MariaDB default. MySQL gives a text default without quotes; MariaDB gives it with quotes.
   * An expression default (`DEFAULT_GENERATED`) stays as it is.
   */
  private fun mysqlDefault(value: String?, extra: String): String? {
    if (value == null || value.equals("NULL", ignoreCase = true)) return null
    if (value.startsWith("'") || NUMBER.matches(value) || "DEFAULT_GENERATED" in extra.uppercase() || value.uppercase().startsWith("CURRENT_TIMESTAMP")) {
      return value
    }
    return "'" + value.replace("\\", "\\\\").replace("'", "''") + "'"
  }

  private fun tableComments(catalog: String?, schema: String?, qualifier: String?, table: String?): Map<String, String> = runCatching {
    when (dialect) {
      JdbcDialect.ORACLE -> query("SELECT TABLE_NAME, COMMENTS FROM all_tab_comments WHERE OWNER = ? AND COMMENTS IS NOT NULL", qualifier)
      JdbcDialect.MYSQL -> query("SELECT TABLE_NAME, TABLE_COMMENT FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_COMMENT <> ''", qualifier)
      else -> meta.getTables(catalog, schema, table ?: "%", null).use { rows ->
        buildMap { while (rows.next()) rows.getString("REMARKS")?.takeIf { it.isNotEmpty() }?.let { put(rows.getString("TABLE_NAME"), it) } }
      }
    }
  }.getOrDefault(emptyMap())

  private fun query(sql: String, parameter: String?): Map<String, String> = connection.prepareStatement(sql).use { statement ->
    statement.setString(1, parameter)
    statement.executeQuery().use { rows -> buildMap { while (rows.next()) put(rows.getString(1), rows.getString(2)) } }
  }

  /** The primary key as pairs of the constraint name and the column name, in the key order. */
  private fun primaryKey(catalog: String?, schema: String?, table: String): List<Pair<String?, String>> = runCatching {
    meta.getPrimaryKeys(catalog, schema, table).use { rows ->
      buildList { while (rows.next()) add(Triple(rows.getShort("KEY_SEQ"), rows.getString("PK_NAME"), rows.getString("COLUMN_NAME"))) }
    }.sortedBy { it.first }.map { it.second to it.third }
  }.getOrDefault(emptyList())

  private fun foreignKeys(catalog: String?, schema: String?, table: String): List<ForeignKeyDef> = runCatching {
    meta.getImportedKeys(catalog, schema, table).use { rows ->
      data class Part(val name: String?, val refSchema: String?, val refTable: String, val column: String, val refColumn: String, val seq: Int, val rule: Int)
      val parts = buildList {
        while (rows.next()) {
          val refSchema = when (dialect) {
            JdbcDialect.MYSQL -> rows.getString("PKTABLE_CAT")
            JdbcDialect.SQLITE -> null
            else -> rows.getString("PKTABLE_SCHEM")
          }
          add(Part(rows.getString("FK_NAME")?.takeIf { it.isNotEmpty() }, refSchema, rows.getString("PKTABLE_NAME"), rows.getString("FKCOLUMN_NAME"),
                   rows.getString("PKCOLUMN_NAME"), rows.getInt("KEY_SEQ"), rows.getInt("DELETE_RULE")))
        }
      }
      parts.groupBy { Triple(it.name, it.refSchema, it.refTable) }.values.map { group ->
        val sorted = group.sortedBy { it.seq }
        val first = sorted.first()
        ForeignKeyDef(first.name, sorted.map { it.column }, first.refSchema, first.refTable, sorted.map { it.refColumn }, deleteRule(first.rule))
      }
    }
  }.getOrDefault(emptyList())

  private fun deleteRule(rule: Int): String? = when (rule) {
    DatabaseMetaData.importedKeyCascade -> "CASCADE"
    DatabaseMetaData.importedKeySetNull -> "SET NULL"
    DatabaseMetaData.importedKeySetDefault -> "SET DEFAULT"
    else -> null
  }

  /**
   * The indexes of a table without the index of the primary key. An index on an expression is not included, because
   * its columns are not names. MySQL makes an index for each foreign key, so an index with the name of a foreign key
   * is not included either.
   */
  private fun indexes(catalog: String?, schema: String?, table: String, keyName: String?, foreignKeys: List<ForeignKeyDef>): List<IndexDef> = runCatching {
    meta.getIndexInfo(catalog, schema, table, false, true).use { rows ->
      data class Part(val name: String, val column: String?, val seq: Int, val unique: Boolean)
      val parts = buildList {
        while (rows.next()) {
          if (rows.getShort("TYPE") == DatabaseMetaData.tableIndexStatistic) continue
          val name = rows.getString("INDEX_NAME") ?: continue
          add(Part(name, rows.getString("COLUMN_NAME"), rows.getInt("ORDINAL_POSITION"), !rows.getBoolean("NON_UNIQUE")))
        }
      }
      val keyNames = foreignKeys.mapNotNull { it.name }.toSet()
      parts.groupBy { it.name }.filter { (name, group) ->
        name != keyName && name != "PRIMARY" && !name.startsWith("sqlite_autoindex_") && !(dialect == JdbcDialect.MYSQL && name in keyNames) &&
        group.all { it.column != null && !it.column.contains('(') && !it.column.startsWith("\"") }
      }.map { (name, group) ->
        val sorted = group.sortedBy { it.seq }
        IndexDef(name, sorted.map { it.column!! }, sorted.first().unique)
      }.sortedBy { it.name }
    }
  }.getOrDefault(emptyList())

  companion object {
    /** At most this many tables go into a schema comparison or a diagram. */
    const val MAX_TABLES = 300
    private const val SQLSERVER_MAX_SIZE = 8000
    private const val MAX_PRECISION = 1000
    private val TABLE_TYPES = arrayOf("TABLE", "PARTITIONED TABLE")
    private val NUMBER = Regex("""-?\d+(\.\d+)?""")
    private val SIZED_TYPES = setOf(Types.CHAR, Types.VARCHAR, Types.NCHAR, Types.NVARCHAR, Types.BINARY, Types.VARBINARY)
    private val SQLSERVER_SIZED = setOf("char", "varchar", "nchar", "nvarchar", "binary", "varbinary")
    private val DECIMAL_TYPES = setOf(Types.DECIMAL, Types.NUMERIC)
  }
}
