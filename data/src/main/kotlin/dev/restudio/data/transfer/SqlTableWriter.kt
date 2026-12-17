package dev.restudio.data.transfer

import dev.restudio.data.DataBundle
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.SpatialValues
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.schema.DdlGenerator
import dev.restudio.data.schema.TableDef
import java.sql.PreparedStatement

/**
 * Writes rows into one target table in batches, with the load mode and the error mode of [spec]. The SQL copy, the
 * MongoDB copy to SQL and the tests use it.
 *
 * Call [add] for each row, then [finish]. After an error, call [fail]: it undoes or keeps the rows, as [spec] says.
 */
class SqlTableWriter(
  private val target: JdbcSession,
  table: TableDef,
  /** The target columns of the values of [add], in their order. */
  columns: List<String>,
  private val spec: TransferSpec,
  private val monitor: TransferMonitor = TransferMonitor.NONE,
  /** About how many rows the writer gets, or -1. */
  private val total: Long = -1,
) {
  private val dialect = target.dialect
  private val ddl = DdlGenerator(dialect)
  private val connection = target.connection
  private val name = ddl.qualified(table.schema, table.name)
  private val definitions = columns.map { column -> table.column(column) ?: error(DataBundle.message("transfer.error.no.columns", table.name)) }
  private val kinds = definitions.map { TypeMapping.parse(it.type, dialect).kind }
  private val identity = dialect == JdbcDialect.SQLSERVER && definitions.any { it.autoIncrement }
  private val autoCommit = connection.autoCommit
  private val statement: PreparedStatement
  private var pending = 0

  /** The rows that the writer added. */
  var written: Long = 0
    private set

  /** The rows that are in the database for sure: all rows after [finish], the committed rows with [ErrorMode.KEEP]. */
  var kept: Long = 0
    private set

  init {
    val placeholders = definitions.mapIndexed { i, column -> placeholder(kinds[i], column.type) }
    val sql = if (spec.mode == LoadMode.UPSERT) {
      val keys = table.primaryKey.filter { it in columns }
      require(keys.isNotEmpty()) { DataBundle.message("transfer.error.no.key", table.name) }
      InsertSql(dialect).upsert(name, columns, keys, placeholders)
    }
    else InsertSql(dialect).insert(name, columns, placeholders)
    if (identity) execute("SET IDENTITY_INSERT $name ON")
    connection.autoCommit = false
    statement = connection.prepareStatement(sql)
  }

  fun add(values: List<Any?>) {
    for (i in kinds.indices) {
      if (!SpatialValues.bind(statement, i + 1, dialect, definitions[i].type, values[i])) TransferValues.bind(statement, i + 1, values[i], kinds[i], dialect)
    }
    statement.addBatch()
    pending++
    written++
    if (pending >= spec.batchSize) {
      flush()
      if (monitor.cancelled) throw TransferCancelledException()
    }
  }

  private fun flush() {
    if (pending == 0) return
    statement.executeBatch()
    pending = 0
    if (spec.onError == ErrorMode.KEEP) {
      connection.commit()
      kept = written
    }
    monitor.rows(written, total)
  }

  fun finish() {
    try {
      flush()
      connection.commit()
      kept = written
    }
    finally {
      close()
    }
    fixSequences()
  }

  /** Ends the writer after an error. With [ErrorMode.KEEP], the committed rows stay. */
  fun fail() {
    runCatching { connection.rollback() }
    close()
  }

  private fun close() {
    runCatching { statement.close() }
    runCatching { connection.autoCommit = autoCommit }
    if (identity) runCatching { execute("SET IDENTITY_INSERT $name OFF") }
  }

  /** A PostgreSQL parameter of a type without an implicit cast from text gets an explicit cast. */
  private fun placeholder(kind: GenericKind, type: String): String =
    if (dialect == JdbcDialect.POSTGRESQL && (kind == GenericKind.JSON || kind == GenericKind.UUID || kind == GenericKind.OTHER || kind.isTime)) "CAST(? AS $type)"
    else "?"

  /** A PostgreSQL sequence of an identity or serial column goes past the copied keys, so the next insert works. */
  private fun fixSequences() {
    if (dialect != JdbcDialect.POSTGRESQL) return
    for (column in definitions.filter { it.autoIncrement || it.type.lowercase().endsWith("serial") }) {
      runCatching {
        execute("SELECT setval(pg_get_serial_sequence(${ddl.literal(name)}, ${ddl.literal(column.name)}), " +
                "COALESCE((SELECT MAX(${ddl.quote(column.name)}) FROM $name), 0) + 1, false)")
      }
    }
  }

  private fun execute(sql: String) {
    connection.createStatement().use { it.execute(sql) }
  }

  companion object {
    /**
     * Makes the target table ready before the rows: it drops and makes the table, or deletes its rows, as [spec] says.
     * [definition] is the table to make; [exists] is true when the target has the table. Gives true when the call made
     * the table.
     */
    fun prepare(target: JdbcSession, spec: TransferSpec, definition: TableDef, exists: Boolean): Boolean {
      val ddl = DdlGenerator(target.dialect)
      fun execute(sql: String) = target.connection.createStatement().use { it.execute(sql) }
      val connection = target.connection
      val auto = connection.autoCommit
      if (!auto) connection.autoCommit = true
      try {
        if (exists && spec.dropExisting) execute(ddl.dropTable(definition.schema, definition.name, false))
        val create = !exists && spec.createTables || exists && spec.dropExisting
        if (create) ddl.createTable(definition).statements.forEach(::execute)
        else if (exists && spec.mode == LoadMode.TRUNCATE) {
          runCatching { execute(ddl.truncate(definition.schema, definition.name)) }
            .recoverCatching { execute("DELETE FROM ${ddl.qualified(definition.schema, definition.name)}") }.getOrThrow()
        }
        else if (!exists) error(DataBundle.message("transfer.error.no.target", definition.name))
        return create
      }
      finally {
        if (!auto) connection.autoCommit = false
      }
    }

    /** Drops a table that a failed transfer made. */
    fun dropQuietly(target: JdbcSession, table: TableDef) {
      val connection = target.connection
      runCatching {
        if (!connection.autoCommit) connection.rollback()
        connection.createStatement().use { it.execute(DdlGenerator(target.dialect).dropTable(table.schema, table.name, false)) }
        if (!connection.autoCommit) connection.commit()
      }
    }
  }
}
