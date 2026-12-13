package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.DockerSupport.cleanup
import dev.restudio.data.DockerSupport.docker
import dev.restudio.data.DockerSupport.freePort
import dev.restudio.data.DockerSupport.retry
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.schema.SchemaObjects
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.RowEdit
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnector
import dev.restudio.data.model.DataKind

/** Oracle, SQL Server and Cassandra against real servers in Docker. */
class DockerEnterpriseTest : BasePlatformTestCase() {
  fun `test Oracle`() {
    if (!DockerSupport.enabled) return
    val name = "restudio-data-oracle"
    val port = freePort()
    cleanup(listOf(name)) {
      docker("run", "-d", "--name", name, "-p", "127.0.0.1:$port:1521", "-e", "ORACLE_PASSWORD=secret",
             "-e", "APP_USER=shop", "-e", "APP_USER_PASSWORD=secret", "gvenzl/oracle-free:23-slim")
      val config = ConnectionConfig().apply { kind = DataKind.ORACLE; host = "localhost"; this.port = port; database = "FREEPDB1"; user = "shop" }
      retry(300) { DataConnector.connect(config, "secret", null) }.use { session ->
        session.execute("CREATE TABLE orders (id NUMBER PRIMARY KEY, customer VARCHAR2(40) NOT NULL, total NUMBER(10,2))")
        session.execute("INSERT INTO orders VALUES (1, 'ada', 120)")
        session.execute("INSERT INTO orders VALUES (2, 'bob', 30)")
        TreeWalk.check(session)
        IndexScenario.check(session, mapOf("orders" to NodeKind.TABLE, "shop" to NodeKind.SCHEMA))
        SqlScenario.check(session, SqlScenario.Dialect(SqlScenario.ANSI, "NVARCHAR2(200)", "NUMBER(10,2)", "DATE", tablesFolder = listOf("SHOP", "tables")))
        // The session format of the dates must not matter.
        session.execute("ALTER SESSION SET NLS_DATE_FORMAT = 'DD-MON-RR'")
        TypesScenario.check(session, TypesScenario.ORACLE, "DATE")
        TypesScenario.checkLimits(session, TypesScenario.ORACLE_LIMITS)
        TypesScenario.checkLimits(session, TypesScenario.Limits("NVARCHAR2", TypesScenario.ORACLE_LIMITS.autoKey))
        session.execute("CREATE TABLE on_null (id NUMBER PRIMARY KEY, a VARCHAR2(5) DEFAULT ON NULL 'x' NOT NULL, b VARCHAR2(5) DEFAULT 'x' NOT NULL)")
        val onNull = (session.execute("SELECT * FROM on_null") as QueryResult.Table).editTarget!!
        assertEquals(listOf(false, true), listOf("A", "B").map { onNull.types.getValue(it).required })
        session.applyEdits(onNull, listOf(RowEdit.Insert(mapOf("ID" to "1", "A" to null))))
        // A ";" at the end of a SQL statement is removed; a PL/SQL block keeps it.
        assertEquals(listOf(listOf("ada")), (session.execute("SELECT customer FROM orders WHERE id = 1;") as QueryResult.Table).rows)
        assertTrue(session.execute("BEGIN NULL; END;") is QueryResult.Message)

        val schema = session.children(null).first()
        assertEquals("SHOP", schema.name)
        assertTrue(session.children(null).none { it.name == "SYS" || it.name == "SYSTEM" })
        val orders = session.children(session.children(schema).first()).single { it.name == "ORDERS" }
        val columns = SchemaObjects.columns(session, orders)
        assertEquals(listOf("ID", "CUSTOMER", "TOTAL"), columns.map { it.name })
        assertEquals(NodeKind.KEY, columns[0].kind)
        assertEquals("varchar2(40) not null", columns[1].detail)
        assertEquals("SELECT * FROM \"SHOP\".\"ORDERS\" FETCH FIRST 100 ROWS ONLY", session.previewQuery(orders))

        val all = session.execute("select * from orders order by id") as QueryResult.Table
        val target = all.editTarget!!
        assertEquals(listOf("ID"), target.keyColumns)
        session.applyEdits(target, listOf(RowEdit.Update(mapOf("ID" to "1"), mapOf("TOTAL" to "99.5")), RowEdit.Delete(mapOf("ID" to "2"))))
        assertEquals(listOf(listOf("1", "ada", "99.5")), (session.execute(session.previewQuery(orders)!!) as QueryResult.Table).rows)
        assertEquals(listOf("ID", "CUSTOMER", "TOTAL"), session.completionModel().tables.single { it.name == "ORDERS" }.columns)
      }
    }
  }

  fun `test SQL Server`() {
    if (!DockerSupport.enabled) return
    val name = "restudio-data-sqlserver"
    val port = freePort()
    cleanup(listOf(name)) {
      // The image has only an x64 build. On an Apple silicon Mac it runs in emulation.
      docker("run", "-d", "--name", name, "--platform", "linux/amd64", "-p", "127.0.0.1:$port:1433", "-e", "ACCEPT_EULA=Y",
             "-e", "MSSQL_SA_PASSWORD=Secret_Passw0rd", "mcr.microsoft.com/mssql/server:2022-latest")
      val master = ConnectionConfig().apply { kind = DataKind.SQLSERVER; host = "localhost"; this.port = port; user = "sa" }
      retry(300) { DataConnector.connect(master, "Secret_Passw0rd", null) }.use { it.execute("CREATE DATABASE shop") }
      val config = master.copy().also { it.database = "shop" }
      DataConnector.connect(config, "Secret_Passw0rd", null).use { session ->
        session.execute("CREATE TABLE orders (id INT PRIMARY KEY, customer NVARCHAR(40) NOT NULL, total DECIMAL(10,2))")
        session.execute("INSERT INTO orders VALUES (1, 'ada', 120), (2, 'bob', 30)")
        TreeWalk.check(session)
        IndexScenario.check(session, mapOf("orders" to NodeKind.TABLE, "dbo" to NodeKind.SCHEMA))
        SqlScenario.check(session, SqlScenario.Dialect(SqlScenario.ANSI, "NVARCHAR(200)", "DECIMAL(10,2)", "DATE", date = { "'$it'" },
                                                       text = { "N'" + it.replace("'", "''") + "'" }, tablesFolder = listOf("dbo", "tables")))
        // The language of the login must not change the order of the day and the month.
        session.execute("SET LANGUAGE British")
        TypesScenario.check(session, TypesScenario.SQLSERVER, "DATETIME")
        TypesScenario.checkLimits(session, TypesScenario.SQLSERVER_LIMITS)
        TypesScenario.checkLimits(session, TypesScenario.Limits("VARCHAR", TypesScenario.SQLSERVER_LIMITS.autoKey))
        val schema = session.children(null).first()
        assertEquals("dbo", schema.name)
        assertTrue(session.children(null).none { it.name == "sys" || it.name.startsWith("db_") })
        val orders = session.children(session.children(schema).first()).single { it.name == "orders" }
        assertEquals(listOf("id", "customer", "total"), SchemaObjects.columns(session, orders).map { it.name })
        assertEquals("SELECT TOP 100 * FROM \"dbo\".\"orders\";", session.previewQuery(orders))
        checkEdits(session, session.previewQuery(orders)!!, "id", "customer")
        assertEquals(listOf("id", "customer", "total"), session.completionModel().tables.single { it.name == "orders" }.columns)
      }
    }
  }

  fun `test Cassandra`() {
    if (!DockerSupport.enabled) return
    val name = "restudio-data-cassandra"
    val port = freePort()
    cleanup(listOf(name)) {
      docker("run", "-d", "--name", name, "-p", "127.0.0.1:$port:9042", "-e", "MAX_HEAP_SIZE=512M", "-e", "HEAP_NEWSIZE=128M", "cassandra:5")
      // The first contact point does not answer. The driver uses the second one.
      val config = ConnectionConfig().apply { kind = DataKind.CASSANDRA; host = "127.0.0.1:${freePort()},127.0.0.1"; this.port = port }
      retry(300) { DataConnector.connect(config, null, null) }.use { session ->
        session.execute("CREATE KEYSPACE shop WITH replication = {'class': 'SimpleStrategy', 'replication_factor': 1};")
        session.execute("CREATE TABLE shop.orders (customer text, id int, total decimal, note text, PRIMARY KEY (customer, id))")
        session.execute("INSERT INTO shop.orders (customer, id, total, note) VALUES ('ada', 1, 120, 'first')")
        session.execute("INSERT INTO shop.orders (customer, id, total, note) VALUES ('ada', 2, 30, 'second')")
        TreeWalk.check(session)
        IndexScenario.check(session, mapOf("orders" to NodeKind.TABLE, "shop" to NodeKind.SCHEMA))
        val keyspaces = session.children(null)
        assertEquals("shop", keyspaces.first().name)
        val orders = session.children(keyspaces.first()).single()
        val columns = session.children(orders)
        assertEquals("text (partition key)", columns.single { it.name == "customer" }.detail)
        assertEquals("int (clustering)", columns.single { it.name == "id" }.detail)
        assertEquals("SELECT * FROM shop.orders LIMIT 100;", session.previewQuery(orders))

        val all = session.execute(session.previewQuery(orders)!!) as QueryResult.Table
        val target = all.editTarget!!
        assertEquals(listOf("customer", "id"), target.keyColumns)
        assertEquals(setOf("note", "total"), target.editableColumns)
        session.applyEdits(target, listOf(
          RowEdit.Update(mapOf("customer" to "ada", "id" to "1"), mapOf("note" to "it's changed", "total" to "99.5")),
          RowEdit.Delete(mapOf("customer" to "ada", "id" to "2")),
        ))
        val after = session.execute("SELECT id, total, note FROM shop.orders WHERE customer = 'ada'") as QueryResult.Table
        assertEquals(listOf(listOf("1", "99.5", "it's changed")), after.rows)
        assertEquals("Not applied: the IF condition is false.",
                     (session.execute("INSERT INTO shop.orders (customer, id) VALUES ('ada', 1) IF NOT EXISTS") as QueryResult.Message).text)
        assertTrue(session.completionModel().tables.any { it.schema == "shop" && it.name == "orders" })
      }
    }
  }

  private fun checkEdits(session: DataSession, query: String, key: String, column: String) {
    val all = session.execute(query) as QueryResult.Table
    val target = all.editTarget!!
    assertEquals(listOf(key), target.keyColumns)
    session.applyEdits(target, listOf(RowEdit.Update(mapOf(key to "1"), mapOf(column to "grace")), RowEdit.Delete(mapOf(key to "2"))))
    val after = session.execute(query) as QueryResult.Table
    assertEquals(listOf("grace"), after.rows.map { it[all.columns.indexOf(column)] })
  }
}
