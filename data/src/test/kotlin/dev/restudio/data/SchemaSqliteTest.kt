package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import dev.restudio.data.schema.DdlGenerator
import dev.restudio.data.schema.SchemaDdl
import dev.restudio.data.schema.SchemaDiff
import dev.restudio.data.schema.SchemaObjects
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

  fun `test a text column without a limit has no size`() {
    session().use { session ->
      session.execute("CREATE TABLE note (id INTEGER PRIMARY KEY, body TEXT, code VARCHAR(20))")
      val table = session.children(session.children(null).single { it.name == "tables" }).single { it.name == "note" }
      assertEquals(listOf("INTEGER", "TEXT", "VARCHAR(20)"), SchemaReader(session.jdbc()!!).tables(emptyMap()).single { it.name == "note" }.columns.map { it.type })
      val columns = session.children(session.children(table)[0])
      assertFalse(columns.toString(), columns.any { "2000000000" in it.toString() })
    }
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

  fun `test a table shows its columns, keys, foreign keys, indexes and triggers in folders`() {
    session().use { session ->
      session.execute("CREATE TABLE a (id INTEGER PRIMARY KEY, code TEXT)")
      session.execute("CREATE UNIQUE INDEX a_code ON a (code)")
      session.execute("CREATE TABLE b (id INTEGER PRIMARY KEY, a_id INTEGER REFERENCES a (id), note TEXT)")
      session.execute("CREATE INDEX b_a ON b (a_id)")
      session.execute("CREATE TRIGGER b_touch AFTER INSERT ON b BEGIN SELECT 1; END")
      val tables = session.children(session.children(null).single { it.name == "tables" })
      val b = tables.single { it.name == "b" }
      val folders = session.children(b)
      assertEquals(listOf("columns", "keys", "foreign keys", "indexes", "triggers"), folders.map { it.name })
      assertTrue(folders.all { it.kind == NodeKind.FOLDER && !it.leaf })
      val columns = session.children(folders[0])
      assertEquals(listOf("id", "a_id", "note"), columns.map { it.name })
      assertEquals(NodeKind.KEY, columns[0].kind)
      // A column keeps the path of its table, so the data editor and the comment action find the table.
      assertEquals(b.path, columns[1].path)
      assertEquals(columns, SchemaObjects.columns(session, b))
      val keys = session.children(folders[1])
      assertEquals(listOf(NodeKind.OTHER), keys.map { it.kind })
      assertEquals("primary key (id)", keys.single().detail)
      assertEquals(listOf("(a_id) \u2192 a(id)"), session.children(folders[2]).map { it.detail })
      assertEquals(listOf("b_a"), session.children(folders[3]).map { it.name })
      assertEquals(listOf("b_touch"), session.children(folders[4]).map { it.name })
      // The unique index of the other table is a key of that table.
      val a = tables.single { it.name == "a" }
      val aKeys = session.children(session.children(a)[1])
      assertEquals(listOf("primary key (id)", "unique (code)"), aKeys.map { it.detail })
      val ddl = SchemaDdl(session.jdbc()!!)
      assertTrue(ddl.ddl(keys.single()), ddl.ddl(keys.single()).startsWith("CREATE TABLE b"))
      assertNull(ddl.dropSql(keys.single()))
      assertEquals("DROP INDEX \"a_code\"", ddl.dropSql(aKeys[1]))
      // A view has only its columns.
      session.execute("CREATE VIEW v AS SELECT id FROM a")
      val view = session.children(session.children(null).single { it.name == "views" }).single()
      assertEquals(listOf("columns"), session.children(view).map { it.name })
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
