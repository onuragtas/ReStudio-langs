package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.admin.Account
import dev.restudio.data.admin.AdminData
import dev.restudio.data.admin.AdminSql
import dev.restudio.data.admin.ColumnFilter
import dev.restudio.data.admin.LockChains
import dev.restudio.data.admin.LockWait
import dev.restudio.data.admin.MaintenanceOperation
import dev.restudio.data.admin.SearchMode
import dev.restudio.data.admin.ValueSearch
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.QueryResult
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import dev.restudio.data.schema.jdbc
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * The server tools against real PostgreSQL and MySQL servers in Docker: the sessions, a lock wait between two sessions,
 * the users, the health, the maintenance and the value search. It runs only with `-Prestudio.data.docker=true`.
 */
class DockerAdminTest : BasePlatformTestCase() {
  fun `test PostgreSQL server tools`() {
    if (!DockerSupport.enabled) return
    withContainer("restudio-admin-test-pg", "postgres:17", 5432, "-e", "POSTGRES_PASSWORD=secret", "-e", "POSTGRES_DB=shop") { port ->
      val config = ConnectionConfig().apply { kind = DataKind.POSTGRESQL; this.port = port; database = "shop"; user = "postgres" }
      check(config, "secret", "public", "SELECT pg_backend_pid()", "integer", "text")
    }
  }

  fun `test MySQL server tools`() {
    if (!DockerSupport.enabled) return
    withContainer("restudio-admin-test-mysql", "mysql:8.4", 3306, "-e", "MYSQL_ROOT_PASSWORD=secret", "-e", "MYSQL_DATABASE=shop") { port ->
      val config = ConnectionConfig().apply { kind = DataKind.MYSQL; this.port = port; database = "shop"; user = "root" }
      check(config, "secret", "shop", "SELECT CONNECTION_ID()", "int", "varchar(100)")
    }
  }

  private fun check(config: ConnectionConfig, password: String, schemaName: String, ownId: String, intType: String, textType: String) {
    connect(config, password).use { main ->
      val jdbc = main.jdbc()!!
      val data = AdminData(jdbc)
      val dialect = jdbc.dialect
      main.execute("CREATE TABLE orders (id $intType PRIMARY KEY, note $textType, amount $intType)")
      main.execute("INSERT INTO orders VALUES (1, 'first', 10), (2, 'the hidden Needle here', 4242)")

      // Sessions: the other session is in the list, and the session of the IDE has the mark.
      connect(config, password).use { other ->
        val otherId = id(other, ownId)
        val rows = data.sessions().rows
        assertTrue(rows.toString(), rows.any { it[0] == otherId && it[9] == "" })
        assertEquals(id(main, ownId), rows.single { it[9] == "*" }[0])
      }

      locks(config, password, data, ownId)
      cancel(config, password, data, ownId, dialect)

      // Users: create, grant, read the privileges, revoke, drop.
      val account = if (dialect == JdbcDialect.MYSQL) Account("reporter", "%") else Account("reporter")
      data.run(listOf(AdminSql.createUserSql(dialect, account, "p'w", login = true)))
      assertTrue(data.users().rows.any { it[0] == "reporter" })
      data.run(AdminSql.grantSql(dialect, listOf("SELECT", "UPDATE"), schemaName, "orders", account, revoke = false))
      val granted = data.privileges(account).rows.joinToString { it.joinToString(" ") }
      assertTrue(granted, granted.contains("SELECT") && granted.contains("UPDATE") && granted.contains("orders"))
      data.run(AdminSql.grantSql(dialect, listOf("UPDATE"), schemaName, "orders", account, revoke = true))
      assertFalse(data.privileges(account).rows.joinToString().contains("UPDATE"))
      // PostgreSQL does not drop a role that still has privileges.
      data.run(AdminSql.grantSql(dialect, listOf("SELECT"), schemaName, "orders", account, revoke = true))
      data.run(listOf(AdminSql.dropUserSql(dialect, account)))
      assertTrue(data.users().rows.none { it[0] == "reporter" })

      // Health.
      val health = data.health(1)
      val metrics = health.metrics.associate { it.key to it.value }
      assertTrue(metrics.toString(), metrics.getValue("version").isNotBlank())
      assertTrue(metrics.toString(), metrics.getValue("uptime").toLong() >= 0)
      assertTrue(metrics.toString(), metrics.getValue("connections").matches(Regex("\\d+ / \\d+")))
      assertTrue(metrics.toString(), metrics.getValue("size").toLong() > 0)
      assertEquals("primary", metrics["role"])
      assertNotNull(health.transactions)

      // Maintenance on the table.
      val schema = data.schemas().single { it.name == schemaName }
      assertTrue(data.tables(schema).contains("orders"))
      for (operation in MaintenanceOperation.of(dialect)) {
        val lines = data.maintain(operation, schema, "orders")
        assertEquals(AdminSql.maintenanceSql(dialect, operation, schemaName, "orders"), lines.first())
        if (dialect == JdbcDialect.MYSQL) assertTrue(lines.toString(), lines.size > 1)
      }
      if (dialect == JdbcDialect.POSTGRESQL) {
        assertTrue(data.maintain(MaintenanceOperation.VACUUM, schema, "orders").size > 1)
      }
      else {
        assertTrue(data.maintain(MaintenanceOperation.CHECK_TABLE, schema, "orders").joinToString().contains("OK"))
      }

      // Value search: the text and the number find the row, and the filter of the data editor finds it again.
      val text = ValueSearch.search(jdbc, schema, "orders", "NEEDLE", SearchMode.CONTAINS, ColumnFilter.TEXT, 100).single()
      assertEquals(listOf("note"), text.columns)
      val number = ValueSearch.search(jdbc, schema, "orders", "4242", SearchMode.NUMBER, ColumnFilter.ALL, 100).single()
      assertEquals(listOf("amount"), number.columns)
      assertEquals(text.where, number.where)
      assertEquals(data.tableNode(schema, "orders").path, text.table.path)
      val count = main.execute("SELECT count(*) FROM orders WHERE ${text.where}") as QueryResult.Table
      assertEquals("1", count.rows.single().single())
      assertTrue(ValueSearch.search(jdbc, schema, "orders", "absent", SearchMode.CONTAINS, ColumnFilter.ALL, 100).isEmpty())
    }
  }

  /** Session A holds a row lock, session B waits for it. The lock list shows the wait; a kill of A frees B. */
  private fun locks(config: ConnectionConfig, password: String, data: AdminData, ownId: String) {
    val a = connect(config, password)
    val b = connect(config, password)
    try {
      val aId = id(a, ownId)
      val bId = id(b, ownId)
      a.setAutoCommit(false)
      a.execute("UPDATE orders SET amount = amount + 1 WHERE id = 1")
      val waiting = CompletableFuture.supplyAsync { b.execute("UPDATE orders SET amount = amount + 1 WHERE id = 1") }
      val wait = poll { data.locks().rows.firstOrNull { it[0] == bId } }
      assertEquals(aId, wait[5])
      assertTrue(wait.toString(), wait[2].contains("UPDATE orders"))
      assertEquals(listOf(bId, aId), LockChains.chain(bId, listOf(LockWait(wait[0], wait[5]))))
      data.kill(aId, cancelOnly = false)
      // B gets the lock after the end of A.
      assertTrue(waiting.get(30, TimeUnit.SECONDS) is QueryResult.Message)
      assertTrue(poll { data.locks().rows.takeIf { rows -> rows.none { it[0] == bId } } }.isEmpty())
    }
    finally {
      runCatching { a.close() }
      b.close()
    }
  }

  /** A cancel stops a long statement, and the session stays open. */
  private fun cancel(config: ConnectionConfig, password: String, data: AdminData, ownId: String, dialect: JdbcDialect) {
    connect(config, password).use { c ->
      val cId = id(c, ownId)
      val sleep = if (dialect == JdbcDialect.POSTGRESQL) "SELECT pg_sleep(60)" else "SELECT SLEEP(60)"
      val running = CompletableFuture.supplyAsync { runCatching { c.execute(sleep) } }
      poll { data.sessions().rows.firstOrNull { it[0] == cId && it[8].contains("60") } }
      data.kill(cId, cancelOnly = true)
      running.get(30, TimeUnit.SECONDS)
      // The session still works.
      assertEquals(cId, id(c, ownId))
    }
  }

  private fun id(session: DataSession, sql: String): String = (session.execute(sql) as QueryResult.Table).rows.single().single()!!

  private fun <T : Any> poll(seconds: Int = 30, read: () -> T?): T {
    val end = System.currentTimeMillis() + seconds * 1000L
    while (true) {
      read()?.let { return it }
      check(System.currentTimeMillis() < end) { "The state did not come" }
      Thread.sleep(300)
    }
  }

  private fun connect(config: ConnectionConfig, password: String): DataSession = DockerSupport.retry { config.kind.adapter().connect(config, password) }

  private fun withContainer(name: String, image: String, port: Int, vararg env: String, block: (Int) -> Unit) {
    val hostPort = DockerSupport.freePort()
    DockerSupport.cleanup(listOf(name)) {
      DockerSupport.docker("run", "-d", "--name", name, "-p", "127.0.0.1:$hostPort:$port", *env, image)
      DockerSupport.waitForPort(hostPort)
      block(hostPort)
    }
  }
}
