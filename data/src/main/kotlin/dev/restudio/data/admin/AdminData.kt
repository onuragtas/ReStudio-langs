package dev.restudio.data.admin

import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.JdbcSession
import java.sql.SQLException

/** A table of texts that the server tools read. */
data class AdminRows(val rows: List<List<String>>) {
  fun column(index: Int): List<String> = rows.map { it[index] }
}

/** One number of the health dashboard. [key] names the message `admin.health.<key>`. */
data class HealthMetric(val key: String, val value: String)

/** The health dashboard of a server. [transactions] is the total count of transactions, for the rate between two reads. */
data class Health(
  val metrics: List<HealthMetric>,
  val longQueries: AdminRows,
  val replication: AdminRows,
  val transactions: Long?,
)

/** A schema (PostgreSQL, Oracle, SQL Server) or a database (MySQL) of a connection. */
data class SchemaRef(val catalog: String?, val schema: String?) {
  val name: String get() = schema ?: catalog ?: "main"

  /** The path of the tree nodes below the schema. */
  val path: Map<String, String>
    get() = buildMap {
      catalog?.let { put(JdbcSession.CATALOG, it) }
      schema?.let { put(JdbcSession.SCHEMA, it) }
    }

  override fun toString(): String = name
}

/**
 * Reads and changes the server data of a SQL connection: the sessions, the locks, the users, the health and the
 * maintenance. All calls block, so do not call them on the EDT.
 */
class AdminData(private val session: JdbcSession) {
  private val dialect: JdbcDialect get() = session.dialect

  fun sessions(): AdminRows = rows(AdminSql.sessionsQuery(dialect))

  /** Ends the session [id], or with [cancelOnly] stops only its statement. */
  fun kill(id: String, cancelOnly: Boolean) {
    val sql = AdminSql.killSql(dialect, id, cancelOnly) ?: throw UnsupportedOperationException()
    session.connection.createStatement().use { it.execute(sql) }
  }

  fun locks(): AdminRows {
    if (dialect != JdbcDialect.MYSQL) return rows(AdminSql.locksQuery(dialect))
    return try {
      rows(AdminSql.locksQuery(dialect))
    }
    catch (_: SQLException) {
      // MariaDB and MySQL 5.7 have the older tables of information_schema.
      rows(AdminSql.mysqlLegacyLocksQuery)
    }
  }

  fun users(): AdminRows = rows(AdminSql.usersQuery(dialect))

  fun privileges(account: Account): AdminRows = rows(AdminSql.privilegesQuery(dialect, account))

  /** Runs [statements] one after the other. */
  fun run(statements: List<String>) {
    session.connection.createStatement().use { statement -> statements.forEach { statement.execute(it) } }
  }

  /** The schemas or the databases of the connection, without the system schemas. SQLite has one schema. */
  fun schemas(): List<SchemaRef> {
    if (dialect == JdbcDialect.SQLITE) return listOf(SchemaRef(null, null))
    return session.children(null).filter { it.kind == NodeKind.SCHEMA || it.kind == NodeKind.DATABASE }
      .map { SchemaRef(it.path[JdbcSession.CATALOG], it.path[JdbcSession.SCHEMA]) }
      .filterNot { it.name.lowercase() in SYSTEM_SCHEMAS || it.name.startsWith("pg_") }
  }

  /** The base tables of [schema], sorted by name. */
  fun tables(schema: SchemaRef): List<String> {
    val catalog = schema.catalog ?: if (dialect == JdbcDialect.SQLSERVER) session.connection.catalog else null
    return session.connection.metaData.getTables(catalog, schema.schema, "%", arrayOf("TABLE")).use { rows ->
      buildList { while (rows.next()) add(rows.getString("TABLE_NAME")) }
    }.filterNot { dialect == JdbcDialect.SQLITE && it.startsWith("sqlite_") }.sortedBy { it.lowercase() }
  }

  /** The table node of [table], with the path that the tree gives it, for the data editor. */
  fun tableNode(schema: SchemaRef, table: String): DataNode =
    DataNode(NodeKind.TABLE, table, schema.path + (JdbcSession.TYPE to "TABLE") + (JdbcSession.TABLE to table))

  /**
   * Runs [operation] on [table] and gives the output lines: the messages of the server, or the result rows. PostgreSQL
   * gives the output of `VERBOSE` as warnings.
   */
  fun maintain(operation: MaintenanceOperation, schema: SchemaRef, table: String): List<String> {
    check(session.isAutoCommit()) { dev.restudio.data.DataBundle.message("admin.maintenance.autocommit") }
    val sql = AdminSql.maintenanceSql(dialect, operation, schema.name, table)
    val lines = mutableListOf(sql)
    session.connection.createStatement().use { statement ->
      var hasRows = statement.execute(sql)
      while (true) {
        if (hasRows) {
          statement.resultSet.use { rows ->
            val count = rows.metaData.columnCount
            while (rows.next()) lines += "  " + (1..count).joinToString(" | ") { rows.getString(it).orEmpty() }
          }
        }
        else if (statement.updateCount == -1) break
        hasRows = statement.moreResults
      }
      var warning = statement.warnings
      while (warning != null) {
        lines += "  " + warning.message
        warning = warning.nextWarning
      }
    }
    return lines
  }

  /** The health numbers, the long statements and the replicas. */
  fun health(longSeconds: Int): Health = when (dialect) {
    JdbcDialect.POSTGRESQL -> postgresHealth(longSeconds)
    JdbcDialect.MYSQL -> mysqlHealth(longSeconds)
    else -> throw UnsupportedOperationException()
  }

  private fun postgresHealth(longSeconds: Int): Health {
    val row = rows(AdminSql.POSTGRES_HEALTH).rows.single()
    val metrics = listOf(
      HealthMetric("version", row[0]),
      HealthMetric("uptime", row[1]),
      HealthMetric("connections", "${row[2]} / ${row[3]}"),
      HealthMetric("size", row[4]),
      HealthMetric("cache", row[5]),
      HealthMetric("locks", row[7]),
      HealthMetric("role", if (row[8] == "t") "replica" else "primary"),
    )
    return Health(metrics, rows(AdminSql.longQueriesQuery(dialect, longSeconds)), rows(AdminSql.POSTGRES_REPLICATION), row[6].toLongOrNull())
  }

  private fun mysqlHealth(longSeconds: Int): Health {
    val status = pairs("SHOW GLOBAL STATUS")
    val variables = pairs("SHOW GLOBAL VARIABLES WHERE Variable_name IN ('max_connections', 'version', 'version_comment')")
    val size = rows(AdminSql.MYSQL_SIZE).rows.single()[0]
    // MySQL 8.0.22 and later have SHOW REPLICA STATUS; MariaDB and older MySQL have SHOW SLAVE STATUS.
    val replica = runCatching { replicaRows("SHOW REPLICA STATUS") }.recoverCatching { replicaRows("SHOW SLAVE STATUS") }.getOrDefault(AdminRows(emptyList()))
    return Health(MysqlHealth.metrics(status, variables, size, replica.rows.isNotEmpty()), rows(AdminSql.longQueriesQuery(dialect, longSeconds)), replica,
                  MysqlHealth.transactions(status))
  }

  /** The replica state of MySQL in the columns of the PostgreSQL replicas: source, state, SQL thread, lag. */
  private fun replicaRows(sql: String): AdminRows = session.connection.createStatement().use { statement ->
    statement.executeQuery(sql).use { rows ->
      val names = (1..rows.metaData.columnCount).map { rows.metaData.getColumnLabel(it).lowercase() }
      fun value(map: Map<String, String>, vararg keys: String) = keys.firstNotNullOfOrNull { map[it.lowercase()] }.orEmpty()
      AdminRows(buildList {
        while (rows.next()) {
          val map = names.mapIndexed { i, name -> name to rows.getString(i + 1).orEmpty() }.toMap()
          add(listOf(value(map, "Source_Host", "Master_Host"), value(map, "Replica_IO_Running", "Slave_IO_Running"),
                     value(map, "Replica_SQL_Running", "Slave_SQL_Running"), value(map, "Seconds_Behind_Source", "Seconds_Behind_Master")))
        }
      })
    }
  }

  private fun pairs(sql: String): Map<String, String> = rows(sql).rows.associate { it[0] to it[1] }

  private fun rows(sql: String): AdminRows = session.connection.createStatement().use { statement ->
    statement.executeQuery(sql).use { rows ->
      val count = rows.metaData.columnCount
      AdminRows(buildList { while (rows.next()) add((1..count).map { rows.getString(it).orEmpty() }) })
    }
  }

  private companion object {
    val SYSTEM_SCHEMAS = setOf("information_schema", "mysql", "performance_schema", "sys")
  }
}

/** The health numbers of MySQL from `SHOW GLOBAL STATUS` and `SHOW GLOBAL VARIABLES`. */
object MysqlHealth {
  fun metrics(status: Map<String, String>, variables: Map<String, String>, size: String, replica: Boolean): List<HealthMetric> {
    val requests = status["Innodb_buffer_pool_read_requests"]?.toDoubleOrNull()
    val reads = status["Innodb_buffer_pool_reads"]?.toDoubleOrNull()
    val hit = if (requests != null && reads != null && requests > 0) "%.2f".format(java.util.Locale.ROOT, 100.0 * (requests - reads) / requests) else ""
    return listOf(
      HealthMetric("version", listOfNotNull(variables["version"], variables["version_comment"]).joinToString(" ")),
      HealthMetric("uptime", status["Uptime"].orEmpty()),
      HealthMetric("connections", "${status["Threads_connected"].orEmpty()} / ${variables["max_connections"].orEmpty()}"),
      HealthMetric("size", size),
      HealthMetric("cache", hit),
      HealthMetric("locks", status["Innodb_row_lock_current_waits"].orEmpty()),
      HealthMetric("slow", status["Slow_queries"].orEmpty()),
      HealthMetric("role", if (replica) "replica" else "primary"),
    )
  }

  /**
   * The count of the statements since the start of the server, or null. MySQL does not count the transactions of the
   * auto-commit mode, so the dashboard shows the statements in a second.
   */
  fun transactions(status: Map<String, String>): Long? = status["Questions"]?.toLongOrNull()
}

/** The transactions in a second between two reads of the total count, or null when it cannot tell. */
fun transactionRate(previous: Long?, previousMillis: Long, current: Long?, currentMillis: Long): Double? {
  if (previous == null || current == null || currentMillis <= previousMillis || current < previous) return null
  return (current - previous) * 1000.0 / (currentMillis - previousMillis)
}
