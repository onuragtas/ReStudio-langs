package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.admin.Account
import dev.restudio.data.admin.AdminData
import dev.restudio.data.admin.AdminSql
import dev.restudio.data.admin.ColumnFilter
import dev.restudio.data.admin.LockChains
import dev.restudio.data.admin.LockWait
import dev.restudio.data.admin.MaintenanceOperation
import dev.restudio.data.admin.MysqlHealth
import dev.restudio.data.admin.SearchColumn
import dev.restudio.data.admin.SearchMode
import dev.restudio.data.admin.ValueSearch
import dev.restudio.data.admin.transactionRate
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import dev.restudio.data.schema.jdbc
import java.math.BigDecimal
import java.nio.file.Files
import java.sql.Types

/** The SQL builders and the parsers of the server tools, without a server. The value search runs on SQLite. */
class AdminLogicTest : BasePlatformTestCase() {
  fun `test kill and cancel statements`() {
    assertEquals("SELECT pg_terminate_backend(42)", AdminSql.killSql(JdbcDialect.POSTGRESQL, "42", false))
    assertEquals("SELECT pg_cancel_backend(42)", AdminSql.killSql(JdbcDialect.POSTGRESQL, "42", true))
    assertEquals("KILL 7", AdminSql.killSql(JdbcDialect.MYSQL, "7", false))
    assertEquals("KILL QUERY 7", AdminSql.killSql(JdbcDialect.MYSQL, "7", true))
    assertEquals("ALTER SYSTEM KILL SESSION '12,345' IMMEDIATE", AdminSql.killSql(JdbcDialect.ORACLE, "12,345", false))
    assertEquals("KILL 55", AdminSql.killSql(JdbcDialect.SQLSERVER, "55", false))
    assertNull(AdminSql.killSql(JdbcDialect.SQLSERVER, "55", true))
    // An id is a number, so no text can go into the statement.
    assertTrue(runCatching { AdminSql.killSql(JdbcDialect.POSTGRESQL, "1; DROP TABLE x", false) }.exceptionOrNull() is IllegalArgumentException)
    assertTrue(runCatching { AdminSql.killSql(JdbcDialect.ORACLE, "1' or '1", false) }.exceptionOrNull() is IllegalArgumentException)
  }

  fun `test queries exist for each server dialect`() {
    for (dialect in JdbcDialect.entries.filter(AdminSql::hasSessions)) {
      assertTrue(AdminSql.sessionsQuery(dialect).startsWith("SELECT"))
      assertTrue(AdminSql.locksQuery(dialect).startsWith("SELECT"))
    }
    assertFalse(AdminSql.hasSessions(JdbcDialect.SQLITE))
    assertTrue(AdminSql.sessionsQuery(JdbcDialect.ORACLE).contains("v\$session"))
  }

  fun `test create, grant, revoke and drop users`() {
    val pg = Account("app\"user")
    assertEquals("CREATE ROLE \"app\"\"user\" WITH LOGIN PASSWORD 'it''s'", AdminSql.createUserSql(JdbcDialect.POSTGRESQL, pg, "it's", login = true))
    assertEquals("CREATE ROLE \"app\"\"user\" WITH NOLOGIN", AdminSql.createUserSql(JdbcDialect.POSTGRESQL, pg, "", login = false))
    assertEquals("CREATE ROLE \"app\"\"user\" WITH LOGIN PASSWORD '********'",
                 AdminSql.createUserSql(JdbcDialect.POSTGRESQL, pg, "secret", login = true, masked = true))
    val my = Account("bob", "%")
    assertEquals("CREATE USER 'bob'@'%' IDENTIFIED BY 'a\\\\b'", AdminSql.createUserSql(JdbcDialect.MYSQL, my, "a\\b", login = true))
    assertEquals("DROP ROLE \"app\"\"user\"", AdminSql.dropUserSql(JdbcDialect.POSTGRESQL, pg))
    assertEquals("DROP USER 'bob'@'%'", AdminSql.dropUserSql(JdbcDialect.MYSQL, my))

    assertEquals(listOf("GRANT SELECT, INSERT ON TABLE \"public\".\"orders\" TO \"r\""),
                 AdminSql.grantSql(JdbcDialect.POSTGRESQL, listOf("SELECT", "INSERT"), "public", "orders", Account("r"), revoke = false))
    assertEquals(listOf("GRANT USAGE ON SCHEMA \"s\" TO \"r\"", "GRANT SELECT ON ALL TABLES IN SCHEMA \"s\" TO \"r\""),
                 AdminSql.grantSql(JdbcDialect.POSTGRESQL, listOf("SELECT"), "s", null, Account("r"), revoke = false))
    assertEquals(listOf("REVOKE SELECT ON ALL TABLES IN SCHEMA \"s\" FROM \"r\""),
                 AdminSql.grantSql(JdbcDialect.POSTGRESQL, listOf("SELECT"), "s", null, Account("r"), revoke = true))
    assertEquals(listOf("GRANT ALL PRIVILEGES ON `shop`.* TO 'bob'@'%'"),
                 AdminSql.grantSql(JdbcDialect.MYSQL, listOf("SELECT", "ALL PRIVILEGES"), "shop", null, my, revoke = false))
    assertEquals(listOf("REVOKE DELETE ON `shop`.`t` FROM 'bob'@'%'"), AdminSql.grantSql(JdbcDialect.MYSQL, listOf("DELETE"), "shop", "t", my, revoke = true))
    assertTrue(runCatching {
      AdminSql.grantSql(JdbcDialect.MYSQL, listOf("SELECT; DROP"), "shop", null, my, revoke = false)
    }.exceptionOrNull() is IllegalArgumentException)
    assertEquals("SHOW GRANTS FOR 'bob'@'%'", AdminSql.privilegesQuery(JdbcDialect.MYSQL, my))
  }

  fun `test maintenance statements`() {
    assertEquals("VACUUM (ANALYZE, VERBOSE) \"public\".\"t\"",
                 AdminSql.maintenanceSql(JdbcDialect.POSTGRESQL, MaintenanceOperation.VACUUM_ANALYZE, "public", "t"))
    assertEquals("REINDEX TABLE \"public\".\"t\"", AdminSql.maintenanceSql(JdbcDialect.POSTGRESQL, MaintenanceOperation.REINDEX, "public", "t"))
    assertEquals("CHECK TABLE `shop`.`t`", AdminSql.maintenanceSql(JdbcDialect.MYSQL, MaintenanceOperation.CHECK_TABLE, "shop", "t"))
    assertEquals(listOf("OPTIMIZE TABLE", "ANALYZE TABLE", "CHECK TABLE"), MaintenanceOperation.of(JdbcDialect.MYSQL).map { it.label })
    assertFalse(MaintenanceOperation.CHECK_TABLE.writes)
    assertTrue(runCatching {
      AdminSql.maintenanceSql(JdbcDialect.MYSQL, MaintenanceOperation.VACUUM, "shop", "t")
    }.exceptionOrNull() is IllegalArgumentException)
  }

  fun `test lock chains`() {
    val waits = listOf(LockWait("3", "2"), LockWait("2", "1"), LockWait("4", "1"))
    assertEquals(listOf("3", "2", "1"), LockChains.chain("3", waits))
    assertEquals(listOf("4", "1"), LockChains.chain("4", waits))
    assertEquals(listOf("1"), LockChains.roots(waits))
    // A deadlock is a cycle. The chain stops, and the cycle has no root.
    val cycle = listOf(LockWait("5", "6"), LockWait("6", "5"))
    assertEquals(listOf("5", "6", "5"), LockChains.chain("5", cycle))
    assertTrue(LockChains.roots(cycle).isEmpty())
  }

  fun `test health numbers`() {
    val metrics = MysqlHealth.metrics(
      mapOf("Uptime" to "100", "Threads_connected" to "3", "Innodb_buffer_pool_read_requests" to "1000", "Innodb_buffer_pool_reads" to "10",
            "Slow_queries" to "2", "Questions" to "500"),
      mapOf("max_connections" to "151", "version" to "8.4.0"), "2048", replica = false,
    ).associate { it.key to it.value }
    assertEquals("3 / 151", metrics["connections"])
    assertEquals("99.00", metrics["cache"])
    assertEquals("primary", metrics["role"])
    assertEquals(500L, MysqlHealth.transactions(mapOf("Questions" to "500")))
    assertEquals(50.0, transactionRate(100, 0, 150, 1000))
    assertNull(transactionRate(null, 0, 150, 1000))
    assertNull(transactionRate(200, 0, 150, 1000))
  }

  fun `test value search queries`() {
    val columns = listOf(SearchColumn("id", Types.INTEGER), SearchColumn("name", Types.VARCHAR), SearchColumn("at", Types.TIMESTAMP),
                         SearchColumn("data", Types.BLOB))
    val text = ValueSearch.query(JdbcDialect.POSTGRESQL, "\"public\".\"t\"", columns, "50%_off", SearchMode.CONTAINS, ColumnFilter.TEXT, 100)!!
    assertEquals("SELECT * FROM \"public\".\"t\" WHERE LOWER(\"name\") LIKE ? ESCAPE '!' LIMIT 100", text.sql)
    assertEquals(listOf("%50!%!_off%"), text.parameters)
    val all = ValueSearch.query(JdbcDialect.MYSQL, "`s`.`t`", columns, "x", SearchMode.EXACT, ColumnFilter.ALL, 10)!!
    assertEquals("SELECT * FROM `s`.`t` WHERE CAST(`id` AS CHAR) = ? OR `name` = ? OR CAST(`at` AS CHAR) = ? LIMIT 10", all.sql)
    assertEquals(listOf("id", "name", "at"), all.columns)
    val number = ValueSearch.query(JdbcDialect.SQLSERVER, "[s].[t]", columns, " 42 ", SearchMode.NUMBER, ColumnFilter.NUMBER, 5)!!
    assertEquals("SELECT TOP 5 * FROM [s].[t] WHERE [id] = ?", number.sql)
    assertEquals(listOf<Any>(BigDecimal("42")), number.parameters)
    assertNull(ValueSearch.query(JdbcDialect.POSTGRESQL, "t", columns, "abc", SearchMode.NUMBER, ColumnFilter.ALL, 5))
    assertNull(ValueSearch.query(JdbcDialect.POSTGRESQL, "t", listOf(SearchColumn("id", Types.INTEGER)), "a", SearchMode.CONTAINS, ColumnFilter.TEXT, 5))
    assertTrue(ValueSearch.matches("4.0", "4", SearchMode.NUMBER))
    assertTrue(ValueSearch.matches("Big NEEDLE", "needle", SearchMode.CONTAINS))
    assertFalse(ValueSearch.matches("needle", "Needle", SearchMode.EXACT))
    assertEquals("\"id\" = '7'", ValueSearch.rowWhere(JdbcDialect.POSTGRESQL, listOf("id"), mapOf("id" to "7", "name" to "x"), "name"))
    assertEquals("`name` = 'it''s'", ValueSearch.rowWhere(JdbcDialect.MYSQL, emptyList(), mapOf("name" to "it's"), "name"))
  }

  fun `test value search on SQLite`() {
    val file = Files.createTempFile("restudio-admin", ".db")
    val config = ConnectionConfig().apply { kind = DataKind.SQLITE; this.file = file.toString() }
    config.kind.adapter().connect(config, null).use { session ->
      session.execute("CREATE TABLE people (id INTEGER PRIMARY KEY, name TEXT, age INTEGER)")
      session.execute("CREATE TABLE notes (body TEXT)")
      session.execute("INSERT INTO people VALUES (1, 'Ada', 36), (2, 'Grace Needle', 45)")
      session.execute("INSERT INTO notes VALUES ('a needle in a haystack'), ('nothing')")
      val jdbc = session.jdbc()!!
      val data = AdminData(jdbc)
      val schema = data.schemas().single()
      assertEquals(listOf("notes", "people"), data.tables(schema))
      val hits = data.tables(schema).flatMap { ValueSearch.search(jdbc, schema, it, "NEEDLE", SearchMode.CONTAINS, ColumnFilter.TEXT, 100) }
      assertEquals(listOf("notes", "people"), hits.map { it.table.name })
      val person = hits.single { it.table.name == "people" }
      assertEquals(listOf("name"), person.columns)
      assertEquals("\"id\" = '2'", person.where)
      assertEquals(mapOf(JdbcSession.TYPE to "TABLE", JdbcSession.TABLE to "people"), person.table.path)
      // The filter of the data editor finds the row again.
      val count = session.execute("SELECT count(*) FROM people WHERE ${person.where}") as dev.restudio.data.api.QueryResult.Table
      assertEquals("1", count.rows.single().single())
      val ages = ValueSearch.search(jdbc, schema, "people", "45", SearchMode.NUMBER, ColumnFilter.NUMBER, 100)
      assertEquals(listOf("age"), ages.single().columns)
    }
  }
}
