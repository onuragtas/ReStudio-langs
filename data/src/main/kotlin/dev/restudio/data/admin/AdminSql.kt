package dev.restudio.data.admin

import dev.restudio.data.api.SqlStyle
import dev.restudio.data.jdbc.JdbcDialect

/**
 * The SQL text of the server tools for each dialect. The functions only make the text. They do not run it, so the unit
 * tests can check them without a database.
 */
object AdminSql {
  /** The quoting of names and texts of [dialect]. */
  fun style(dialect: JdbcDialect): SqlStyle = when (dialect) {
    JdbcDialect.MYSQL -> SqlStyle("`", backslashEscapes = true)
    JdbcDialect.SQLSERVER -> SqlStyle("[")
    else -> SqlStyle("\"")
  }

  // Sessions

  /** True when the server tab can show the sessions and the locks of [dialect]. */
  fun hasSessions(dialect: JdbcDialect): Boolean = dialect != JdbcDialect.SQLITE

  /** True when the server tab can show the users, the health and the maintenance of [dialect]. */
  fun hasUsers(dialect: JdbcDialect): Boolean = dialect == JdbcDialect.POSTGRESQL || dialect == JdbcDialect.MYSQL

  /**
   * The sessions of the server. The columns are, in this order: id, user, database, application, client, state,
   * seconds, wait, query, own. The column "own" is `*` for the session of the IDE.
   */
  fun sessionsQuery(dialect: JdbcDialect): String = when (dialect) {
    JdbcDialect.POSTGRESQL -> """
      SELECT pid, coalesce(usename, ''), coalesce(datname, ''), coalesce(application_name, ''), coalesce(client_addr::text, ''),
        coalesce(state, ''), coalesce(floor(extract(epoch FROM now() - coalesce(query_start, backend_start)))::bigint, 0),
        coalesce(wait_event_type || ': ' || wait_event, ''), coalesce(query, ''), CASE WHEN pid = pg_backend_pid() THEN '*' ELSE '' END
      FROM pg_stat_activity WHERE backend_type = 'client backend' ORDER BY 7 DESC""".trimIndent()
    JdbcDialect.MYSQL -> """
      SELECT ID, USER, coalesce(DB, ''), '', HOST, COMMAND, TIME, coalesce(STATE, ''), coalesce(INFO, ''),
        CASE WHEN ID = CONNECTION_ID() THEN '*' ELSE '' END
      FROM information_schema.PROCESSLIST ORDER BY TIME DESC""".trimIndent()
    JdbcDialect.ORACLE -> """
      SELECT s.sid || ',' || s.serial#, s.username, s.schemaname, s.program, s.machine, s.status, s.last_call_et, s.event,
        q.sql_text, CASE WHEN s.sid = sys_context('USERENV', 'SID') THEN '*' ELSE '' END
      FROM v${'$'}session s LEFT JOIN v${'$'}sql q ON q.sql_id = s.sql_id AND q.child_number = s.sql_child_number
      WHERE s.type = 'USER' ORDER BY s.last_call_et DESC""".trimIndent()
    JdbcDialect.SQLSERVER -> """
      SELECT s.session_id, s.login_name, DB_NAME(s.database_id), s.program_name, s.host_name, coalesce(r.status, s.status),
        DATEDIFF(SECOND, coalesce(r.start_time, s.last_request_start_time), GETDATE()), coalesce(r.wait_type, ''), coalesce(t.text, ''),
        CASE WHEN s.session_id = @@SPID THEN '*' ELSE '' END
      FROM sys.dm_exec_sessions s LEFT JOIN sys.dm_exec_requests r ON r.session_id = s.session_id
      OUTER APPLY sys.dm_exec_sql_text(r.sql_handle) t
      WHERE s.is_user_process = 1 ORDER BY 7 DESC""".trimIndent()
    JdbcDialect.SQLITE -> unsupported(dialect)
  }

  /**
   * The statement that ends the session [id]. With [cancelOnly], it stops only the running statement, and the session
   * stays open. Gives null when [dialect] cannot cancel a statement of another session.
   */
  fun killSql(dialect: JdbcDialect, id: String, cancelOnly: Boolean): String? {
    val pattern = if (dialect == JdbcDialect.ORACLE) ORACLE_SESSION else NUMBER
    require(pattern.matches(id)) { "Not a session id: $id" }
    return when (dialect) {
      JdbcDialect.POSTGRESQL -> if (cancelOnly) "SELECT pg_cancel_backend($id)" else "SELECT pg_terminate_backend($id)"
      JdbcDialect.MYSQL -> if (cancelOnly) "KILL QUERY $id" else "KILL $id"
      JdbcDialect.ORACLE -> if (cancelOnly) "ALTER SYSTEM CANCEL SQL '$id'" else "ALTER SYSTEM KILL SESSION '$id' IMMEDIATE"
      JdbcDialect.SQLSERVER -> if (cancelOnly) null else "KILL $id"
      JdbcDialect.SQLITE -> unsupported(dialect)
    }
  }

  // Locks

  /**
   * The sessions that wait for a lock, with the session that holds the lock. The columns are, in this order: waiting
   * id, waiting user, waiting query, seconds, lock, blocking id, blocking user, blocking state, blocking query.
   */
  fun locksQuery(dialect: JdbcDialect): String = when (dialect) {
    JdbcDialect.POSTGRESQL -> """
      SELECT w.pid, coalesce(w.usename, ''), coalesce(w.query, ''), coalesce(floor(extract(epoch FROM now() - w.query_start))::bigint, 0),
        coalesce((SELECT string_agg(l.locktype || ' ' || l.mode || coalesce(' ' || l.relation::regclass::text, ''), ', ')
                  FROM pg_locks l WHERE l.pid = w.pid AND NOT l.granted), ''),
        b.pid, coalesce(b.usename, ''), coalesce(b.state, ''), coalesce(b.query, '')
      FROM pg_stat_activity w CROSS JOIN LATERAL unnest(pg_blocking_pids(w.pid)) AS bp(pid)
      JOIN pg_stat_activity b ON b.pid = bp.pid
      ORDER BY 4 DESC, 1""".trimIndent()
    // MySQL 8 has the locks in performance_schema. See mysqlLegacyLocksQuery for MariaDB and MySQL 5.7.
    JdbcDialect.MYSQL -> """
      SELECT rt.trx_mysql_thread_id, coalesce(rp.USER, ''), coalesce(rt.trx_query, ''), TIMESTAMPDIFF(SECOND, rt.trx_wait_started, NOW()),
        coalesce(concat(l.LOCK_TYPE, ' ', l.LOCK_MODE, ' ', l.OBJECT_SCHEMA, '.', l.OBJECT_NAME), ''),
        bt.trx_mysql_thread_id, coalesce(bp.USER, ''), coalesce(bp.COMMAND, bt.trx_state), coalesce(bt.trx_query, '')
      FROM performance_schema.data_lock_waits w
      JOIN information_schema.INNODB_TRX rt ON rt.trx_id = w.REQUESTING_ENGINE_TRANSACTION_ID
      JOIN information_schema.INNODB_TRX bt ON bt.trx_id = w.BLOCKING_ENGINE_TRANSACTION_ID
      LEFT JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
      LEFT JOIN information_schema.PROCESSLIST rp ON rp.ID = rt.trx_mysql_thread_id
      LEFT JOIN information_schema.PROCESSLIST bp ON bp.ID = bt.trx_mysql_thread_id
      ORDER BY 4 DESC""".trimIndent()
    JdbcDialect.ORACLE -> """
      SELECT w.sid || ',' || w.serial#, w.username, coalesce(q.sql_text, ''), round(w.wait_time_micro / 1000000), w.event,
        b.sid || ',' || b.serial#, b.username, b.status, coalesce(bq.sql_text, '')
      FROM v${'$'}session w JOIN v${'$'}session b ON b.sid = w.blocking_session
      LEFT JOIN v${'$'}sql q ON q.sql_id = w.sql_id AND q.child_number = w.sql_child_number
      LEFT JOIN v${'$'}sql bq ON bq.sql_id = b.sql_id AND bq.child_number = b.sql_child_number
      WHERE w.blocking_session IS NOT NULL ORDER BY 4 DESC""".trimIndent()
    JdbcDialect.SQLSERVER -> """
      SELECT r.session_id, s.login_name, coalesce(t.text, ''), r.wait_time / 1000, coalesce(r.wait_type, '') + ' ' + coalesce(r.wait_resource, ''),
        r.blocking_session_id, coalesce(bs.login_name, ''), coalesce(br.status, bs.status, ''), coalesce(bt.text, '')
      FROM sys.dm_exec_requests r JOIN sys.dm_exec_sessions s ON s.session_id = r.session_id
      OUTER APPLY sys.dm_exec_sql_text(r.sql_handle) t
      LEFT JOIN sys.dm_exec_sessions bs ON bs.session_id = r.blocking_session_id
      LEFT JOIN sys.dm_exec_requests br ON br.session_id = r.blocking_session_id
      OUTER APPLY sys.dm_exec_sql_text(br.sql_handle) bt
      WHERE r.blocking_session_id <> 0 ORDER BY 4 DESC""".trimIndent()
    JdbcDialect.SQLITE -> unsupported(dialect)
  }

  /** The lock waits of MariaDB and MySQL 5.7, which have no `performance_schema.data_lock_waits`. Same columns. */
  val mysqlLegacyLocksQuery: String = """
    SELECT rt.trx_mysql_thread_id, coalesce(rp.USER, ''), coalesce(rt.trx_query, ''), TIMESTAMPDIFF(SECOND, rt.trx_wait_started, NOW()),
      coalesce(concat(l.lock_type, ' ', l.lock_mode, ' ', l.lock_table), ''),
      bt.trx_mysql_thread_id, coalesce(bp.USER, ''), coalesce(bp.COMMAND, bt.trx_state), coalesce(bt.trx_query, '')
    FROM information_schema.INNODB_LOCK_WAITS w
    JOIN information_schema.INNODB_TRX rt ON rt.trx_id = w.requesting_trx_id
    JOIN information_schema.INNODB_TRX bt ON bt.trx_id = w.blocking_trx_id
    LEFT JOIN information_schema.INNODB_LOCKS l ON l.lock_id = w.requested_lock_id
    LEFT JOIN information_schema.PROCESSLIST rp ON rp.ID = rt.trx_mysql_thread_id
    LEFT JOIN information_schema.PROCESSLIST bp ON bp.ID = bt.trx_mysql_thread_id
    ORDER BY 4 DESC""".trimIndent()

  // Users and roles

  /** The users and roles. The columns are: name, host (MySQL; empty for PostgreSQL), kind, attributes, member of. */
  fun usersQuery(dialect: JdbcDialect): String = when (dialect) {
    JdbcDialect.POSTGRESQL -> """
      SELECT r.rolname, '', CASE WHEN r.rolcanlogin THEN 'user' ELSE 'role' END,
        concat_ws(', ', CASE WHEN r.rolsuper THEN 'superuser' END, CASE WHEN r.rolcreatedb THEN 'create db' END,
                  CASE WHEN r.rolcreaterole THEN 'create role' END),
        coalesce((SELECT string_agg(b.rolname, ', ' ORDER BY b.rolname) FROM pg_auth_members m JOIN pg_roles b ON b.oid = m.roleid
                  WHERE m.member = r.oid), '')
      FROM pg_roles r WHERE r.rolname !~ '^pg_' ORDER BY 1""".trimIndent()
    JdbcDialect.MYSQL -> "SELECT User, Host, 'user', CASE WHEN Super_priv = 'Y' THEN 'super' ELSE '' END, '' FROM mysql.user ORDER BY 1, 2"
    else -> unsupported(dialect)
  }

  /**
   * The query of the privileges of [account]. PostgreSQL gives the columns object and privileges. MySQL gives one
   * `GRANT` statement in each row.
   */
  fun privilegesQuery(dialect: JdbcDialect, account: Account): String {
    val style = style(dialect)
    return when (dialect) {
      JdbcDialect.POSTGRESQL -> """
        SELECT table_schema || '.' || table_name, string_agg(privilege_type, ', ' ORDER BY privilege_type)
        FROM information_schema.table_privileges WHERE grantee = ${style.literal(account.name)}
        GROUP BY table_schema, table_name ORDER BY 1""".trimIndent()
      JdbcDialect.MYSQL -> "SHOW GRANTS FOR ${account(dialect, account)}"
      else -> unsupported(dialect)
    }
  }

  /** The name of [account] in a statement: `"name"` for PostgreSQL, `'name'@'host'` for MySQL. */
  fun account(dialect: JdbcDialect, account: Account): String {
    val style = style(dialect)
    return if (dialect == JdbcDialect.MYSQL) style.literal(account.name) + "@" + style.literal(account.host.ifEmpty { "%" })
    else style.name(account.name)
  }

  /**
   * The statement that makes the user [account]. With [login] false, PostgreSQL makes a role without login. With
   * [masked], the password shows as stars, for the preview.
   */
  fun createUserSql(dialect: JdbcDialect, account: Account, password: String, login: Boolean, masked: Boolean = false): String {
    require(account.name.isNotBlank()) { "The user name is empty" }
    val style = style(dialect)
    val secret = if (masked) "'" + "*".repeat(8) + "'" else style.literal(password)
    return when (dialect) {
      JdbcDialect.POSTGRESQL -> buildString {
        append("CREATE ROLE ").append(account(dialect, account))
        append(if (login) " WITH LOGIN" else " WITH NOLOGIN")
        if (password.isNotEmpty()) append(" PASSWORD ").append(secret)
      }
      JdbcDialect.MYSQL -> buildString {
        append("CREATE USER ").append(account(dialect, account))
        if (password.isNotEmpty()) append(" IDENTIFIED BY ").append(secret)
      }
      else -> unsupported(dialect)
    }
  }

  /** The statement that drops [account]. */
  fun dropUserSql(dialect: JdbcDialect, account: Account): String = when (dialect) {
    JdbcDialect.POSTGRESQL -> "DROP ROLE ${account(dialect, account)}"
    JdbcDialect.MYSQL -> "DROP USER ${account(dialect, account)}"
    else -> unsupported(dialect)
  }

  /** The privileges that the grant dialog offers. */
  val PRIVILEGES: List<String> = listOf("SELECT", "INSERT", "UPDATE", "DELETE", "ALL PRIVILEGES")

  /**
   * The statements that grant (or with [revoke], revoke) [privileges] on the table [table] of [schema] to [account]. A
   * null [table] means all the tables of the schema. A PostgreSQL grant on a schema also grants `USAGE` on it.
   */
  fun grantSql(dialect: JdbcDialect, privileges: List<String>, schema: String, table: String?, account: Account, revoke: Boolean): List<String> {
    require(privileges.isNotEmpty()) { "No privileges" }
    require(privileges.all { it in PRIVILEGES }) { "Unknown privilege: $privileges" }
    require(schema.isNotBlank()) { "The schema is empty" }
    val style = style(dialect)
    val list = if ("ALL PRIVILEGES" in privileges) "ALL PRIVILEGES" else privileges.joinToString(", ")
    val verb = if (revoke) "REVOKE" else "GRANT"
    val direction = if (revoke) "FROM" else "TO"
    val who = account(dialect, account)
    return when (dialect) {
      JdbcDialect.POSTGRESQL -> if (table != null) listOf("$verb $list ON TABLE ${style.name(schema)}.${style.name(table)} $direction $who")
      else listOfNotNull(
        "GRANT USAGE ON SCHEMA ${style.name(schema)} TO $who".takeIf { !revoke },
        "$verb $list ON ALL TABLES IN SCHEMA ${style.name(schema)} $direction $who",
      )
      JdbcDialect.MYSQL -> listOf("$verb $list ON ${style.name(schema)}.${table?.let(style::name) ?: "*"} $direction $who")
      else -> unsupported(dialect)
    }
  }

  // Maintenance

  /** The statement of [operation] on the table [table] of [schema]. */
  fun maintenanceSql(dialect: JdbcDialect, operation: MaintenanceOperation, schema: String, table: String): String {
    require(dialect == operation.dialect) { "$operation is not for $dialect" }
    val style = style(dialect)
    return operation.sql.replace("%T", style.name(schema) + "." + style.name(table))
  }

  // Health

  /**
   * The health numbers of PostgreSQL in one row: version, uptime seconds, connections, max connections, database size,
   * cache hit percent, transactions, waiting locks, recovery (`t` on a replica).
   */
  const val POSTGRES_HEALTH: String = """
    SELECT version(), floor(extract(epoch FROM now() - pg_postmaster_start_time()))::bigint,
      (SELECT count(*) FROM pg_stat_activity WHERE backend_type = 'client backend'), current_setting('max_connections'),
      pg_database_size(current_database()),
      (SELECT round(100.0 * sum(blks_hit) / nullif(sum(blks_hit) + sum(blks_read), 0), 2) FROM pg_stat_database),
      (SELECT sum(xact_commit + xact_rollback) FROM pg_stat_database),
      (SELECT count(*) FROM pg_locks WHERE NOT granted),
      CASE WHEN pg_is_in_recovery() THEN 't' ELSE 'f' END"""

  /** The replicas of a PostgreSQL primary: client, state, sync state, replay lag. */
  const val POSTGRES_REPLICATION: String =
    "SELECT coalesce(client_addr::text, application_name), state, sync_state, coalesce(replay_lag::text, '') FROM pg_stat_replication"

  /**
   * The statements that run longer than [seconds]: id, user, seconds, query. The session of the IDE is not in the list.
   */
  fun longQueriesQuery(dialect: JdbcDialect, seconds: Int): String = when (dialect) {
    JdbcDialect.POSTGRESQL -> """
      SELECT pid, coalesce(usename, ''), floor(extract(epoch FROM now() - query_start))::bigint, query FROM pg_stat_activity
      WHERE state = 'active' AND pid <> pg_backend_pid() AND query_start < now() - interval '$seconds seconds' ORDER BY 3 DESC""".trimIndent()
    JdbcDialect.MYSQL -> """
      SELECT ID, USER, TIME, coalesce(INFO, '') FROM information_schema.PROCESSLIST
      WHERE COMMAND NOT IN ('Sleep', 'Daemon', 'Binlog Dump') AND ID <> CONNECTION_ID() AND TIME >= $seconds ORDER BY TIME DESC""".trimIndent()
    else -> unsupported(dialect)
  }

  /** The size of the current MySQL database in bytes. */
  const val MYSQL_SIZE: String =
    "SELECT coalesce(sum(data_length + index_length), 0) FROM information_schema.TABLES WHERE table_schema = DATABASE()"

  private val NUMBER = Regex("\\d+")
  private val ORACLE_SESSION = Regex("\\d+,\\d+")

  private fun unsupported(dialect: JdbcDialect): Nothing = throw UnsupportedOperationException("Not supported for $dialect")
}

/** A database user or role. [host] is the host part of a MySQL account; PostgreSQL has none. */
data class Account(val name: String, val host: String = "") {
  override fun toString(): String = if (host.isEmpty()) name else "$name@$host"
}

/** A maintenance statement. `%T` in [sql] is the quoted table. [writes] is false for a statement that only reads. */
enum class MaintenanceOperation(val dialect: JdbcDialect, val label: String, val sql: String, val writes: Boolean = true) {
  VACUUM(JdbcDialect.POSTGRESQL, "VACUUM", "VACUUM (VERBOSE) %T"),
  VACUUM_ANALYZE(JdbcDialect.POSTGRESQL, "VACUUM ANALYZE", "VACUUM (ANALYZE, VERBOSE) %T"),
  VACUUM_FULL(JdbcDialect.POSTGRESQL, "VACUUM FULL", "VACUUM (FULL, VERBOSE) %T"),
  ANALYZE(JdbcDialect.POSTGRESQL, "ANALYZE", "ANALYZE VERBOSE %T"),
  REINDEX(JdbcDialect.POSTGRESQL, "REINDEX", "REINDEX TABLE %T"),
  OPTIMIZE(JdbcDialect.MYSQL, "OPTIMIZE TABLE", "OPTIMIZE TABLE %T"),
  ANALYZE_TABLE(JdbcDialect.MYSQL, "ANALYZE TABLE", "ANALYZE TABLE %T"),
  CHECK_TABLE(JdbcDialect.MYSQL, "CHECK TABLE", "CHECK TABLE %T", writes = false);

  override fun toString(): String = label

  companion object {
    fun of(dialect: JdbcDialect): List<MaintenanceOperation> = entries.filter { it.dialect == dialect }
  }
}

/** One session that waits for a lock that the session [blocking] holds. */
data class LockWait(val waiting: String, val blocking: String)

/** The chains of lock waits. */
object LockChains {
  /**
   * The chain of [id]: the session itself, the session that blocks it, the session that blocks that one, and so on. A
   * cycle (a deadlock) ends the chain at the first session that is already in it.
   */
  fun chain(id: String, waits: List<LockWait>): List<String> {
    val blockers = waits.groupBy({ it.waiting }, { it.blocking })
    val chain = mutableListOf(id)
    var current = id
    while (true) {
      val next = blockers[current]?.firstOrNull() ?: break
      chain += next
      if (chain.count { it == next } > 1) break
      current = next
    }
    return chain
  }

  /** The sessions that block other sessions but do not wait themselves: the heads of the chains. */
  fun roots(waits: List<LockWait>): List<String> {
    val waiting = waits.map { it.waiting }.toSet()
    return waits.map { it.blocking }.distinct().filter { it !in waiting }
  }
}
