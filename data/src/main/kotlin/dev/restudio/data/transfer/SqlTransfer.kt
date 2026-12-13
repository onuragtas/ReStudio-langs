package dev.restudio.data.transfer

import dev.restudio.data.DataBundle
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.schema.DdlGenerator
import dev.restudio.data.schema.SchemaReader
import dev.restudio.data.schema.TableDef
import java.sql.ResultSet

/**
 * Copies tables from one SQL connection to another, also between dialects. The rows stream: the source reads with a
 * fetch size and the target writes in batches. The calls block, so do not call them on the EDT.
 */
class SqlTransfer(private val source: JdbcSession, private val target: JdbcSession, private val spec: TransferSpec) {
  private val from = source.dialect
  private val to = target.dialect
  private val sourceDdl = DdlGenerator(from)
  private val targetDdl = DdlGenerator(to)

  /**
   * The plan of one table. [target] is the definition of the target table: the mapped table, or the table that exists.
   * [create] holds the statements that make the table.
   */
  data class TablePlan(val source: TableDef, val target: TableDef, val exists: Boolean, val create: List<String>, val drop: String?)

  /** The tables in the order of their foreign keys, and the warnings of the DDL. */
  data class Plan(val tables: List<TablePlan>, val warnings: List<String>) {
    /** The DDL of the plan: the drops in the reverse order, then the new tables. */
    fun ddl(): List<String> = tables.reversed().mapNotNull { it.drop } + tables.flatMap { it.create }

    fun ddlText(): String = buildString {
      warnings.distinct().forEach { append("-- ").append(it).append('\n') }
      ddl().forEach { append(it).append(";\n\n") }
    }
  }

  /** Reads the source tables and the target schema, and makes the DDL. It does not change the target. */
  fun plan(): Plan {
    val reader = SchemaReader(source)
    val defs = if (spec.objects.isEmpty()) reader.tables(spec.sourcePath, Int.MAX_VALUE)
    else spec.objects.map { reader.table(spec.sourcePath + (JdbcSession.TABLE to it)) }
    val warnings = mutableListOf<String>()
    defs.filter { it.columns.isEmpty() }.forEach { warnings += DataBundle.message("transfer.warning.no.table", it.name) }
    val targetReader = SchemaReader(target)
    val schema = targetReader.qualifier(spec.targetPath)
    val existing = targetReader.tableNames(spec.targetPath)
    val created = HashSet<String>()
    val plans = TransferOrder.sort(defs.filter { it.columns.isNotEmpty() }).map { table ->
      val found = existing.firstOrNull { it == table.name } ?: existing.firstOrNull { it.equals(table.name, ignoreCase = true) }
      val drop = found != null && spec.dropExisting
      val create = found == null && spec.createTables || drop
      val mapped = TypeMapping.mapTable(table, from, to, schema, created)
      if (create) created += table.name
      val dropped = table.foreignKeys.filter { it.refTable != table.name && it.refTable !in created }
      if (create && dropped.isNotEmpty()) warnings += DataBundle.message("transfer.warning.fk", table.name, dropped.joinToString { it.refTable })
      val script = if (create) targetDdl.createTable(mapped).also { warnings += it.warnings }.statements else emptyList()
      val targetDef = when {
        found != null && !drop -> targetReader.table(spec.targetPath + (JdbcSession.TABLE to found))
        create -> mapped
        else -> mapped.copy(columns = emptyList())
      }
      TablePlan(table, targetDef, found != null && !drop, script, if (drop) targetDdl.dropTable(schema, found, false) else null)
    }
    return Plan(plans, warnings)
  }

  /** Runs [plan]: the DDL first, then the rows of each table. An error of one table does not stop the other tables. */
  fun run(plan: Plan, monitor: TransferMonitor): TransferSummary {
    val errors = HashMap<String, String>()
    val made = HashSet<String>()
    withAutoCommit {
      for (table in plan.tables.reversed()) {
        val drop = table.drop ?: continue
        runCatching { execute(drop) }.onFailure { errors[table.source.name] = message(it) }
      }
      for (table in plan.tables) {
        if (table.source.name in errors || table.create.isEmpty()) continue
        runCatching { table.create.forEach(::execute) }
          .onSuccess { made += table.source.name }
          .onFailure { errors[table.source.name] = message(it) }
      }
      if (spec.mode == LoadMode.TRUNCATE) {
        for (table in plan.tables.reversed().filter { it.exists && it.source.name !in errors }) {
          val name = table.target.name
          runCatching { execute(targetDdl.truncate(table.target.schema, name)) }
            .recoverCatching { execute("DELETE FROM ${targetDdl.qualified(table.target.schema, name)}") }
            .onFailure { errors[table.source.name] = message(it) }
        }
      }
    }
    val items = mutableListOf<TransferItem>()
    var cancelled = false
    for ((index, table) in plan.tables.withIndex()) {
      val name = table.source.name
      if (cancelled || monitor.cancelled) {
        cancelled = true
        break
      }
      monitor.item(name, index, plan.tables.size)
      errors[name]?.let {
        items += TransferItem(name, 0, it)
        continue
      }
      if (table.target.columns.isEmpty()) {
        items += TransferItem(name, 0, DataBundle.message("transfer.error.no.target", name))
        continue
      }
      val result = load(table, monitor)
      if (result.error != null && spec.onError == ErrorMode.ROLLBACK && name in made) SqlTableWriter.dropQuietly(target, table.target)
      if (result.error == CANCELLED) cancelled = true
      items += result
    }
    return TransferSummary(items, cancelled, plan.warnings)
  }

  /** Copies the rows of one table. */
  private fun load(table: TablePlan, monitor: TransferMonitor): TransferItem {
    val name = table.source.name
    val targetColumns = table.target.columns.associateBy { it.name.lowercase() }
    val pairs = table.source.columns.mapNotNull { column -> targetColumns[column.name.lowercase()]?.let { column to it } }
    if (pairs.isEmpty()) return TransferItem(name, 0, DataBundle.message("transfer.error.no.columns", name))
    val sourceName = sourceDdl.qualified(table.source.schema, name)
    val select = "SELECT ${pairs.joinToString(", ") { sourceDdl.quote(it.first.name) }} FROM $sourceName"
    val total = runCatching { count("SELECT COUNT(*) FROM $sourceName") }.getOrDefault(-1L)
    val writer = try {
      SqlTableWriter(target, table.target, pairs.map { it.second.name }, spec, monitor, total)
    }
    catch (e: Exception) {
      return TransferItem(name, 0, message(e))
    }
    val connection = source.connection
    val sourceAuto = connection.autoCommit
    try {
      // PostgreSQL streams the rows only inside a transaction.
      if (from == JdbcDialect.POSTGRESQL) connection.autoCommit = false
      connection.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY).use { query ->
        query.fetchSize = spec.batchSize
        query.executeQuery(select).use { rows ->
          val read = TransferValues.reader(rows, from, pairs.map { it.first.type })
          while (rows.next()) writer.add(pairs.indices.map(read))
        }
      }
      writer.finish()
      return TransferItem(name, writer.written)
    }
    catch (e: Exception) {
      writer.fail()
      return TransferItem(name, if (spec.onError == ErrorMode.KEEP) writer.kept else 0, if (e is TransferCancelledException) CANCELLED else message(e))
    }
    finally {
      if (from == JdbcDialect.POSTGRESQL) runCatching {
        connection.rollback()
        connection.autoCommit = sourceAuto
      }
    }
  }

  private fun count(sql: String): Long = source.connection.createStatement().use { statement ->
    statement.executeQuery(sql).use { rows -> if (rows.next()) rows.getLong(1) else -1 }
  }

  private fun execute(sql: String) {
    target.connection.createStatement().use { it.execute(sql) }
  }

  private fun withAutoCommit(block: () -> Unit) {
    val connection = target.connection
    val auto = connection.autoCommit
    if (!auto) connection.autoCommit = true
    try {
      block()
    }
    finally {
      if (!auto) connection.autoCommit = false
    }
  }

  companion object {
    /** The error text of an item that the user stopped. */
    val CANCELLED: String get() = DataBundle.message("transfer.cancelled")

    fun message(e: Throwable): String = e.message ?: e.javaClass.simpleName
  }
}
