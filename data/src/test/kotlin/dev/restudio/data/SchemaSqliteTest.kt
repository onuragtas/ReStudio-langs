package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import dev.restudio.data.schema.DdlGenerator
import dev.restudio.data.schema.SchemaDdl
import dev.restudio.data.schema.SchemaDiff
import dev.restudio.data.schema.SchemaReader
import dev.restudio.data.schema.jdbc
import java.nio.file.Files

/** The schema tools against SQLite files. SQLite needs no server. */
class SchemaSqliteTest : BasePlatformTestCase() {
  private fun session(): DataSession {
    val file = Files.createTempFile("restudio-schema", ".db")
    return ConnectionConfig().apply { kind = DataKind.SQLITE; this.file = file.toString() }.let { it.kind.adapter().connect(it, null) }
  }

  fun `test create, alter, show DDL and drop`() {
    session().use { SchemaScenario.check(it, emptyMap(), null, "INTEGER", "VARCHAR") }
  }

  fun `test triggers in the tree with their DDL`() {
    session().use { session ->
      session.execute("CREATE TABLE log (id INTEGER PRIMARY KEY, text TEXT)")
      session.execute("CREATE TRIGGER log_trim AFTER INSERT ON log BEGIN DELETE FROM log WHERE id < NEW.id - 100; END")
      val triggers = session.children(session.children(null).single { it.name == "triggers" })
      val trigger = triggers.single()
      assertEquals("log_trim", trigger.name)
      assertEquals(NodeKind.OTHER, trigger.kind)
      val ddl = SchemaDdl(session.jdbc()!!)
      assertTrue(ddl.ddl(trigger), ddl.ddl(trigger).startsWith("CREATE TRIGGER log_trim"))
      assertEquals("DROP TRIGGER \"log_trim\"", ddl.dropSql(trigger))
      session.execute(ddl.dropSql(trigger)!!)
      assertTrue(session.children(session.children(null).single { it.name == "triggers" }).isEmpty())
    }
  }

  fun `test compare two files and run the migration`() {
    session().use { source ->
      session().use { target ->
        source.execute("CREATE TABLE a (id INTEGER PRIMARY KEY, name VARCHAR(20) NOT NULL DEFAULT 'x')")
        source.execute("CREATE TABLE b (id INTEGER PRIMARY KEY, a_id INTEGER REFERENCES a (id))")
        source.execute("CREATE INDEX b_a ON b (a_id)")
        target.execute("CREATE TABLE a (id INTEGER PRIMARY KEY)")
        target.execute("CREATE TABLE gone (id INTEGER)")
        val sourceTables = SchemaReader(source.jdbc()!!).tables(emptyMap())
        val targetTables = SchemaReader(target.jdbc()!!).tables(emptyMap())
        assertEquals(3, SchemaDiff.compare(sourceTables, targetTables).size)
        val script = SchemaDiff.migration(sourceTables, targetTables, DdlGenerator(source.jdbc()!!.dialect), null, dropExtra = true)
        script.statements.forEach { target.execute(it) }
        assertEquals(emptyList<String>(), SchemaDiff.compare(sourceTables, SchemaReader(target.jdbc()!!).tables(emptyMap())).map { it.text() })
      }
    }
  }
}
