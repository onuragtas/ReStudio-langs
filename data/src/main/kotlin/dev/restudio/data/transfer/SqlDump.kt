package dev.restudio.data.transfer

import dev.restudio.data.DataBundle
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.SpatialValues
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.model.StatementSplitter
import dev.restudio.data.schema.DdlGenerator
import dev.restudio.data.schema.SchemaReader
import java.io.Writer
import java.math.BigDecimal
import java.sql.ResultSet

/**
 * Writes the tables of a schema to a SQL file: the CREATE TABLE statements, then one INSERT for each row. The names in
 * the file have no schema, so the file loads into the schema of the connection that runs it. [dialect] is the SQL
 * dialect of the file; the column types go through [TypeMapping].
 */
class SqlDump(private val source: JdbcSession, private val path: Map<String, String>, private val tables: List<String>, private val dialect: JdbcDialect = source.dialect) {
  private val sourceDdl = DdlGenerator(source.dialect)
  private val ddl = DdlGenerator(dialect)

  /** Writes the file. Without [schema] the file has no CREATE TABLE statements; without [data] it has no INSERT statements. */
  fun write(out: Writer, monitor: TransferMonitor = TransferMonitor.NONE, schema: Boolean = true, data: Boolean = true): TransferSummary {
    val reader = SchemaReader(source)
    val defs = TransferOrder.sort(
      if (tables.isEmpty()) reader.tables(path, Int.MAX_VALUE) else tables.map { reader.table(path + (JdbcSession.TABLE to it)) }.filter { it.columns.isNotEmpty() },
    )
    out.write("-- ${DataBundle.message("transfer.dump.header", ddl.dialectName(), defs.size)}\n\n")
    val created = HashSet<String>()
    val warnings = mutableListOf<String>()
    for (table in defs) {
      if (!schema) break
      val mapped = TypeMapping.mapTable(table, source.dialect, dialect, null, created)
      created += table.name
      val script = ddl.createTable(mapped)
      warnings += script.warnings
      out.write(script.text())
      out.write("\n")
    }
    val items = mutableListOf<TransferItem>()
    if (!data) return TransferSummary(defs.map { TransferItem(it.name, 0) }, warnings = warnings)
    for ((index, table) in defs.withIndex()) {
      if (monitor.cancelled) return TransferSummary(items, cancelled = true, warnings = warnings)
      monitor.item(table.name, index, defs.size)
      val types = table.columns.map { TypeMapping.map(it.type, source.dialect, dialect) }
      val kinds = types.map { TypeMapping.parse(it, dialect).kind }
      val insert = "INSERT INTO ${ddl.quote(table.name)} (${table.columns.joinToString(", ") { ddl.quote(it.name) }}) VALUES ("
      val select = "SELECT ${table.columns.joinToString(", ") { sourceDdl.quote(it.name) }} FROM ${sourceDdl.qualified(table.schema, table.name)}"
      var rows = 0L
      val connection = source.connection
      val auto = connection.autoCommit
      try {
        if (source.dialect == JdbcDialect.POSTGRESQL) connection.autoCommit = false
        connection.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY).use { statement ->
          statement.fetchSize = FETCH_SIZE
          statement.executeQuery(select).use { result ->
            val read = TransferValues.reader(result, source.dialect, table.columns.map { it.type })
            while (result.next()) {
              out.write(insert)
              out.write(kinds.indices.joinToString(", ") { i -> read(i).let { SpatialValues.literal(dialect, types[i], it) ?: literal(it, kinds[i]) } })
              out.write(");\n")
              rows++
              if (rows % FETCH_SIZE == 0L) {
                monitor.rows(rows, -1)
                if (monitor.cancelled) throw TransferCancelledException()
              }
            }
          }
        }
        out.write("\n")
        items += TransferItem(table.name, rows)
      }
      catch (e: TransferCancelledException) {
        items += TransferItem(table.name, rows, SqlTransfer.CANCELLED)
        return TransferSummary(items, cancelled = true, warnings = warnings)
      }
      catch (e: Exception) {
        items += TransferItem(table.name, rows, SqlTransfer.message(e))
      }
      finally {
        if (source.dialect == JdbcDialect.POSTGRESQL) runCatching {
          connection.rollback()
          connection.autoCommit = auto
        }
      }
    }
    return TransferSummary(items, warnings = warnings.distinct())
  }

  /** The SQL literal of [value] for a column of the kind [kind]. */
  fun literal(value: Any?, kind: GenericKind): String = when {
    value == null -> "NULL"
    kind == GenericKind.BOOLEAN && dialect == JdbcDialect.POSTGRESQL -> (TransferValues.truth(value) ?: false).toString().uppercase()
    kind == GenericKind.BOOLEAN -> if (TransferValues.truth(value) == true) "1" else "0"
    value is Boolean -> if (value) "1" else "0"
    value is BigDecimal -> value.toPlainString()
    value is Double && (value.isNaN() || value.isInfinite()) -> "NULL"
    value is Number -> value.toString()
    value is ByteArray -> bytes(value)
    dialect == JdbcDialect.ORACLE && kind == GenericKind.DATE -> "DATE " + ddl.literal(TransferValues.text(value).take(DATE_LENGTH))
    dialect == JdbcDialect.ORACLE && (kind == GenericKind.TIMESTAMP || kind == GenericKind.TIMESTAMPTZ) -> "TIMESTAMP " + ddl.literal(TransferValues.text(value))
    else -> ddl.literal(TransferValues.text(value))
  }

  private fun bytes(value: ByteArray): String {
    val hex = value.joinToString("") { "%02x".format(it) }
    return when (dialect) {
      JdbcDialect.POSTGRESQL -> "decode('$hex', 'hex')"
      JdbcDialect.MYSQL, JdbcDialect.SQLITE -> "X'$hex'"
      JdbcDialect.SQLSERVER -> "0x$hex"
      JdbcDialect.ORACLE -> "HEXTORAW('$hex')"
    }
  }

  companion object {
    private const val FETCH_SIZE = 1000
    private const val DATE_LENGTH = 10

    /**
     * Runs the statements of the SQL file [text] on [session], one after the other. The first error stops the load.
     * Gives the number of statements that ran. The calls block, so do not call them on the EDT.
     */
    fun load(session: JdbcSession, text: String, monitor: TransferMonitor = TransferMonitor.NONE): TransferSummary {
      val statements = StatementSplitter.split(text).map { it.substring(text).trim().removeSuffix(";").trim() }.filter { it.isNotEmpty() }
      monitor.item(DataBundle.message("transfer.load.item"), 0, 1)
      var done = 0L
      for (sql in statements) {
        if (monitor.cancelled) return TransferSummary(listOf(TransferItem(DataBundle.message("transfer.load.item"), done)), cancelled = true)
        try {
          session.connection.createStatement().use { it.execute(sql) }
        }
        catch (e: Exception) {
          val error = DataBundle.message("transfer.load.error", done + 1, sql.take(ERROR_TEXT), SqlTransfer.message(e))
          return TransferSummary(listOf(TransferItem(DataBundle.message("transfer.load.item"), done, error)))
        }
        done++
        if (done % FETCH_SIZE == 0L) monitor.rows(done, statements.size.toLong())
      }
      if (!session.connection.autoCommit) session.connection.commit()
      return TransferSummary(listOf(TransferItem(DataBundle.message("transfer.load.item"), done)))
    }

    private const val ERROR_TEXT = 200
  }
}
