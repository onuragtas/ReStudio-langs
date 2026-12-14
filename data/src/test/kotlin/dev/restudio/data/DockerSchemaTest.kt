package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import dev.restudio.data.schema.DdlGenerator
import dev.restudio.data.schema.SchemaDdl
import dev.restudio.data.schema.SchemaObjects
import dev.restudio.data.schema.jdbc
import dev.restudio.data.ui.TreeBulk

/**
 * The schema tools against real PostgreSQL and MySQL servers in Docker. It runs only with `-Prestudio.data.docker=true`.
 * It starts its own containers and removes them at the end.
 */
class DockerSchemaTest : BasePlatformTestCase() {
  fun `test PostgreSQL schema tools`() {
    if (!DockerSupport.enabled) return
    withContainer("restudio-schema-test-pg", "postgres:17", 5432, "-e", "POSTGRES_PASSWORD=secret", "-e", "POSTGRES_DB=shop") { port ->
      val config = ConnectionConfig().apply { kind = DataKind.POSTGRESQL; this.port = port; database = "shop"; user = "postgres" }
      connect(config, "secret").use { session ->
        session.execute("CREATE SCHEMA other")
        SchemaScenario.check(session, mapOf(JdbcSession.SCHEMA to "public"), mapOf(JdbcSession.SCHEMA to "other"), "integer", "varchar")
        objects(session)
        linkedTables(session)
      }
    }
  }

  /** The bulk drop and truncate of tables with foreign keys, in the order that PostgreSQL refuses. */
  private fun linkedTables(session: DataSession) {
    session.execute("CREATE TABLE bulk_a (id int PRIMARY KEY)")
    session.execute("CREATE TABLE bulk_b (id int REFERENCES bulk_a (id))")
    session.execute("INSERT INTO bulk_a VALUES (1)")
    session.execute("INSERT INTO bulk_b VALUES (1)")
    DdlGenerator(JdbcDialect.POSTGRESQL).truncate(listOf("public" to "bulk_a", "public" to "bulk_b")).forEach(session::execute)
    assertEquals("0", SchemaObjects.rows(session.jdbc()!!, "SELECT count(*)::text FROM bulk_a").single().single())
    val result = TreeBulk.run(listOf("DROP TABLE public.bulk_a", "DROP TABLE public.bulk_b")) { session.execute(it) }
    assertEquals(2, result.done)
  }

  fun `test MySQL schema tools`() {
    if (!DockerSupport.enabled) return
    withContainer("restudio-schema-test-mysql", "mysql:8.4", 3306, "-e", "MYSQL_ROOT_PASSWORD=secret", "-e", "MYSQL_DATABASE=sales") { port ->
      val config = ConnectionConfig().apply { kind = DataKind.MYSQL; this.port = port; database = "sales"; user = "root" }
      connect(config, "secret").use { session ->
        session.execute("CREATE DATABASE other")
        SchemaScenario.check(session, mapOf(JdbcSession.CATALOG to "sales"), mapOf(JdbcSession.CATALOG to "other"), "int", "varchar")
        session.execute("CREATE TABLE sales.events (id int, at date) PARTITION BY RANGE (YEAR(at)) " +
                        "(PARTITION p2025 VALUES LESS THAN (2026), PARTITION p2026 VALUES LESS THAN (2027))")
        session.execute("CREATE PROCEDURE sales.touch() SELECT 1")
        val database = session.children(null).single { it.name == "sales" }
        val folders = session.children(database).map { it.name }
        assertEquals(listOf("tables", "views", "indexes", "triggers", "routines"), folders)
        val events = session.children(session.children(database).single { it.name == "tables" }).single { it.name == "events" }
        val partitions = session.children(events).filter { it.path[SchemaObjects.OBJECT_TYPE] == SchemaObjects.PARTITION }
        assertEquals(listOf("p2025", "p2026"), partitions.map { it.name })
        val routine = session.children(session.children(database).single { it.name == "routines" }).single()
        val ddl = SchemaDdl(session.jdbc()!!)
        assertTrue(ddl.ddl(routine), ddl.ddl(routine).contains("PROCEDURE `touch`"))
        assertEquals("DROP PROCEDURE `sales`.`touch`", ddl.dropSql(routine))
        assertEquals("ALTER TABLE `sales`.`events` DROP PARTITION `p2025`", ddl.dropSql(partitions.first()))
        TreeWalk.check(session)
      }
    }
  }

  /** The PostgreSQL objects: a view, a sequence, a function, a trigger, an extension and the partitions of a table. */
  private fun objects(session: DataSession) {
    session.execute("CREATE VIEW v_one AS SELECT 1 AS x")
    session.execute("CREATE SEQUENCE seq_orders START WITH 10 INCREMENT BY 5")
    session.execute("CREATE FUNCTION add_one(a integer) RETURNS integer LANGUAGE sql AS 'SELECT a + 1'")
    session.execute("CREATE TABLE audit (id integer)")
    session.execute("CREATE FUNCTION audit_fn() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RETURN NEW; END'")
    session.execute("CREATE TRIGGER audit_tr BEFORE INSERT ON audit FOR EACH ROW EXECUTE FUNCTION audit_fn()")
    session.execute("CREATE TABLE events (id int, at date) PARTITION BY RANGE (at)")
    session.execute("CREATE TABLE events_2026 PARTITION OF events FOR VALUES FROM ('2026-01-01') TO ('2027-01-01')")
    session.execute("CREATE EXTENSION IF NOT EXISTS pg_trgm")
    val ddl = SchemaDdl(session.jdbc()!!)
    val top = session.children(null)
    val public = top.single { it.name == "public" }
    val folders = session.children(public)
    assertEquals(listOf("tables", "views", "indexes", "triggers", "sequences", "routines"), folders.map { it.name })
    fun objects(folder: String) = session.children(folders.single { it.name == folder })

    val view = session.children(folders.single { it.name == "views" }).single { it.name == "v_one" }
    assertTrue(ddl.ddl(view), ddl.ddl(view).startsWith("CREATE OR REPLACE VIEW \"public\".\"v_one\" AS"))
    val sequence = objects("sequences").single { it.name == "seq_orders" }
    assertTrue(ddl.ddl(sequence), ddl.ddl(sequence).contains("START WITH 10 INCREMENT BY 5"))
    val function = objects("routines").single { it.name == "add_one" }
    assertTrue(ddl.ddl(function), ddl.ddl(function).contains("CREATE OR REPLACE FUNCTION public.add_one(a integer)"))
    assertEquals("DROP FUNCTION \"public\".\"add_one\"(a integer)", ddl.dropSql(function))
    val trigger = objects("triggers").single { it.name == "audit_tr" }
    assertTrue(ddl.ddl(trigger), ddl.ddl(trigger).startsWith("CREATE TRIGGER audit_tr BEFORE INSERT ON"))
    assertEquals("DROP TRIGGER \"audit_tr\" ON \"public\".\"audit\"", ddl.dropSql(trigger))
    val extension = session.children(top.single { it.name == "extensions" }).single { it.name == "pg_trgm" }
    assertTrue(ddl.ddl(extension), ddl.ddl(extension).startsWith("CREATE EXTENSION IF NOT EXISTS \"pg_trgm\""))
    assertEquals("DROP EXTENSION \"pg_trgm\"", ddl.dropSql(extension))
    val events = session.children(folders.single { it.name == "tables" }).single { it.name == "events" }
    val partitions = session.children(session.children(events).single { it.name == "partitions" })
    assertEquals(listOf("events_2026"), partitions.map { it.name })
    assertEquals(NodeKind.TABLE, partitions.single().kind)
    assertTrue(partitions.single().detail.orEmpty(), partitions.single().detail.orEmpty().startsWith("FOR VALUES FROM ('2026-01-01')"))
    // The DROP statements run.
    listOf(function, trigger, extension, sequence, view).forEach { session.execute(ddl.dropSql(it)!!) }
    assertTrue(objects("routines").none { it.name == "add_one" })
    TreeWalk.check(session)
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
