package dev.restudio.data.jdbc

import dev.restudio.data.types.ColumnKind
import dev.restudio.data.types.ColumnType
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.ResultSet
import java.sql.Types

/** Reads the types of the columns of one table, with the NOT NULL columns. */
internal class TableTypes(private val connection: Connection, private val dialect: JdbcDialect) {
  private class Column(val name: String, val type: ColumnType, val notNull: Boolean, val default: Boolean, val filled: Boolean)

  fun read(catalog: String?, schema: String?, table: String, keys: List<String>): Map<String, ColumnType> {
    val utf8 = dialect == JdbcDialect.ORACLE && oracleIsUtf8()
    val columns = connection.metaData.getColumns(catalog, schema, table, "%").use { rows ->
      buildList {
        while (rows.next()) {
          // The table name is a pattern: the name "a_b" also finds the table "axb".
          val sameSchema = schema == null || rows.getString("TABLE_SCHEM").let { it == null || it.equals(schema, ignoreCase = true) }
          if (sameSchema && rows.getString("TABLE_NAME").equals(table, ignoreCase = true)) add(column(rows, keys, utf8))
        }
      }
    }
    // A trigger can fill a column that has no value.
    val checksNull = columns.any { it.notNull } && !hasFillingTrigger(catalog, schema, table)
    val onNull = if (checksNull && dialect == JdbcDialect.ORACLE) oracleDefaultOnNull(schema, table) else null
    return columns.associate { column ->
      val required = checksNull && column.notNull && !column.filled
      column.name to column.type.copy(required = required && !acceptsNull(column, onNull), needsValue = required && !column.default)
    }
  }

  /** Reads the fields in their order, because Oracle gives the default as a stream. */
  private fun column(rows: ResultSet, keys: List<String>, utf8: Boolean): Column {
    val name = rows.getString("COLUMN_NAME")
    val jdbcType = rows.getInt("DATA_TYPE")
    val typeName = rows.getString("TYPE_NAME").orEmpty()
    val size = rows.getInt("COLUMN_SIZE")
    val scale = rows.getInt("DECIMAL_DIGITS")
    val notNull = rows.getInt("NULLABLE") == DatabaseMetaData.columnNoNulls
    val default = rows.getString("COLUMN_DEF") != null
    val bytes = rows.getInt("CHAR_OCTET_LENGTH")
    val type = if (dialect == JdbcDialect.POSTGRESQL && jdbcType == Types.ARRAY && typeName.startsWith("_")) ColumnTypes.array(typeName, size, scale)
               else ColumnTypes.of(dialect, typeName, size, scale)
    // A failed read is not fatal: some drivers do not have these two fields.
    val automatic = listOf("IS_AUTOINCREMENT", "IS_GENERATEDCOLUMN").any { field -> runCatching { rows.getString(field) }.getOrNull() == "YES" }
    val filled = automatic ||
                 // The key "INTEGER PRIMARY KEY" of SQLite gets the next number.
                 dialect == JdbcDialect.SQLITE && keys == listOf(name) && typeName.equals("INTEGER", ignoreCase = true) ||
                 // The row version of SQL Server.
                 dialect == JdbcDialect.SQLSERVER && typeName.lowercase() in setOf("timestamp", "rowversion")
    // The default of a domain is not in the metadata of the column.
    return Column(name, if (utf8) ColumnTypes.withBytes(type, bytes) else type, notNull, default || jdbcType == Types.DISTINCT, filled)
  }

  /** True when a null gives the default: a DEFAULT ON NULL of Oracle, and a TIMESTAMP of MariaDB and of an old MySQL. */
  private fun acceptsNull(column: Column, onNull: Set<String>?): Boolean = column.default && when (dialect) {
    JdbcDialect.ORACLE -> onNull == null || column.name in onNull
    JdbcDialect.MYSQL -> column.type.kind == ColumnKind.TIMESTAMP
    else -> false
  }

  /** The columns with DEFAULT ON NULL, or null when the server is older than Oracle 12 and cannot tell. */
  private fun oracleDefaultOnNull(schema: String?, table: String): Set<String>? = runCatching {
    query("SELECT LISTAGG(column_name, CHR(10)) FROM all_tab_columns WHERE default_on_null = 'YES' AND owner = ? AND table_name = ?", schema, table)
      .orEmpty().lines().toSet()
  }.getOrNull()

  /** The limit in bytes is known only for a database that keeps its texts in UTF-8. */
  private fun oracleIsUtf8(): Boolean = runCatching {
    query("SELECT value FROM nls_database_parameters WHERE parameter = 'NLS_CHARACTERSET'") == "AL32UTF8"
  }.getOrDefault(false)

  /** True when a trigger or the server can set a column before the NOT NULL check. An error also gives true, so that the check is never too strict. */
  private fun hasFillingTrigger(catalog: String?, schema: String?, table: String): Boolean = runCatching {
    when (dialect) {
      // A trigger of SQLite cannot change the new row.
      JdbcDialect.SQLITE -> false
      // The bits of "tgtype" are 2 for BEFORE and 64 for INSTEAD OF.
      JdbcDialect.POSTGRESQL -> query("""SELECT 1 FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE NOT t.tgisinternal AND t.tgtype & 66 <> 0 AND n.nspname = ? AND c.relname = ?""", schema, table) != null
      JdbcDialect.MYSQL -> query("""SELECT 1 FROM information_schema.triggers
        WHERE action_timing = 'BEFORE' AND event_object_schema = ? AND event_object_table = ?""", catalog, table) != null
      JdbcDialect.ORACLE -> query("""SELECT 1 FROM all_triggers
        WHERE status = 'ENABLED' AND trigger_type NOT LIKE 'AFTER%' AND table_owner = ? AND table_name = ?""", schema, table) != null
      // A temporal table has columns that the server fills.
      JdbcDialect.SQLSERVER -> query("""SELECT 1 FROM sys.tables t JOIN sys.schemas s ON s.schema_id = t.schema_id WHERE s.name = ? AND t.name = ?
        AND (t.temporal_type = 2 OR EXISTS (SELECT 1 FROM sys.triggers g WHERE g.parent_id = t.object_id AND g.is_instead_of_trigger = 1))""", schema, table) != null
    }
  }.getOrDefault(true)

  /** The first field of the first row, or null. */
  private fun query(sql: String, vararg parameters: String?): String? = connection.prepareStatement(sql).use { statement ->
    parameters.forEachIndexed { i, value -> statement.setString(i + 1, value) }
    statement.executeQuery().use { if (it.next()) it.getString(1) else null }
  }
}
