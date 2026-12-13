package dev.restudio.data.transfer

import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.schema.DdlGenerator
import dev.restudio.data.schema.TableDef

/**
 * The order of the tables of a transfer: a table comes after the tables that its foreign keys point to. Then the
 * inserts do not break a foreign key. A cycle of keys keeps the order of the names for the tables in the cycle.
 */
object TransferOrder {
  fun sort(tables: List<TableDef>): List<TableDef> {
    val byName = tables.associateBy { it.name }
    val done = LinkedHashSet<String>()
    val visiting = HashSet<String>()
    fun visit(table: TableDef) {
      if (table.name in done || !visiting.add(table.name)) return
      table.foreignKeys.mapNotNull { byName[it.refTable] }.filter { it.name != table.name }.sortedBy { it.name.lowercase() }.forEach(::visit)
      visiting.remove(table.name)
      done += table.name
    }
    tables.sortedBy { it.name.lowercase() }.forEach(::visit)
    return done.map { byName.getValue(it) }
  }
}

/**
 * The insert statements of a transfer for one dialect. [placeholders] holds one parameter text for each column, for
 * example `?` or `CAST(? AS jsonb)`.
 */
class InsertSql(private val dialect: JdbcDialect) {
  private val generator = DdlGenerator(dialect)

  fun insert(table: String, columns: List<String>, placeholders: List<String> = columns.map { "?" }): String =
    "INSERT INTO $table (${names(columns)}) VALUES (${placeholders.joinToString(", ")})"

  /**
   * The statement that inserts a row, or changes the row with the same [keys]. PostgreSQL and SQLite use
   * `ON CONFLICT`, MySQL uses `ON DUPLICATE KEY UPDATE`, Oracle and SQL Server use `MERGE`.
   */
  fun upsert(table: String, columns: List<String>, keys: List<String>, placeholders: List<String> = columns.map { "?" }): String {
    require(keys.isNotEmpty() && columns.containsAll(keys))
    val others = columns.filter { it !in keys }
    val q = generator::quote
    return when (dialect) {
      JdbcDialect.POSTGRESQL, JdbcDialect.SQLITE -> {
        val action = if (others.isEmpty()) "DO NOTHING" else "DO UPDATE SET " + others.joinToString(", ") { "${q(it)} = EXCLUDED.${q(it)}" }
        insert(table, columns, placeholders) + " ON CONFLICT (${names(keys)}) $action"
      }
      JdbcDialect.MYSQL -> {
        val set = (others.ifEmpty { keys.take(1) }).joinToString(", ") { "${q(it)} = VALUES(${q(it)})" }
        insert(table, columns, placeholders) + " ON DUPLICATE KEY UPDATE $set"
      }
      JdbcDialect.ORACLE -> {
        val select = columns.indices.joinToString(", ") { "${placeholders[it]} AS ${q(columns[it])}" }
        "MERGE INTO $table d USING (SELECT $select FROM dual) s ON (${on(keys)})" + update(others) + insertPart(columns)
      }
      JdbcDialect.SQLSERVER -> {
        "MERGE INTO $table AS d USING (VALUES (${placeholders.joinToString(", ")})) AS s (${names(columns)}) ON ${on(keys)}" +
        update(others) + insertPart(columns) + ";"
      }
    }
  }

  private fun on(keys: List<String>) = keys.joinToString(" AND ") { "d.${generator.quote(it)} = s.${generator.quote(it)}" }

  private fun update(others: List<String>): String =
    if (others.isEmpty()) "" else " WHEN MATCHED THEN UPDATE SET " + others.joinToString(", ") { "d.${generator.quote(it)} = s.${generator.quote(it)}" }

  private fun insertPart(columns: List<String>): String =
    " WHEN NOT MATCHED THEN INSERT (${names(columns)}) VALUES (${columns.joinToString(", ") { "s.${generator.quote(it)}" }})"

  private fun names(columns: List<String>) = columns.joinToString(", ") { generator.quote(it) }
}
