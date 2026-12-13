package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.QueryResult
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.ConnectionType
import dev.restudio.data.model.DataKind
import dev.restudio.data.schema.ColumnDef
import dev.restudio.data.schema.ForeignKeyDef
import dev.restudio.data.schema.IndexDef
import dev.restudio.data.schema.TableDef
import dev.restudio.data.schema.jdbc
import dev.restudio.data.transfer.ErrorMode
import dev.restudio.data.transfer.GenericKind
import dev.restudio.data.transfer.InsertSql
import dev.restudio.data.transfer.LoadMode
import dev.restudio.data.transfer.MongoTransfer
import dev.restudio.data.transfer.SavedTransfer
import dev.restudio.data.transfer.SqlDump
import dev.restudio.data.transfer.TransferActions
import dev.restudio.data.transfer.TransferOrder
import dev.restudio.data.transfer.TransferSpec
import dev.restudio.data.transfer.TransferTasks
import dev.restudio.data.transfer.Transfers
import dev.restudio.data.transfer.TypeMapping
import org.bson.BsonDocument
import java.io.StringWriter
import java.nio.file.Files

/** The logic of the transfers: the type mapping, the table order, the upsert SQL, the saved tasks, and SQLite copies. */
class TransferLogicTest : BasePlatformTestCase() {
  fun `test type mapping between dialects`() {
    fun map(type: String, from: JdbcDialect, to: JdbcDialect) = TypeMapping.map(type, from, to)
    val my = JdbcDialect.MYSQL
    val pg = JdbcDialect.POSTGRESQL
    val lite = JdbcDialect.SQLITE
    val ora = JdbcDialect.ORACLE
    val ms = JdbcDialect.SQLSERVER
    assertEquals("integer", map("int", my, pg))
    assertEquals("bigint", map("int unsigned", my, pg))
    assertEquals("numeric(20)", map("bigint unsigned", my, pg))
    assertEquals("boolean", map("tinyint(1)", my, pg))
    assertEquals("smallint", map("tinyint", my, pg))
    assertEquals("varchar(40)", map("varchar(40)", my, pg))
    assertEquals("numeric(10,2)", map("decimal(10,2)", my, pg))
    assertEquals("timestamp", map("datetime(6)", my, pg))
    assertEquals("text", map("longtext", my, pg))
    assertEquals("jsonb", map("json", my, pg))
    assertEquals("bytea", map("blob", my, pg))
    assertEquals("varchar(255)", map("enum('a','b')", my, pg))
    assertEquals("double precision", map("double", my, pg))
    assertEquals("real", map("float", my, pg))

    assertEquals("tinyint(1)", map("bool", pg, my))
    assertEquals("int", map("int4", pg, my))
    assertEquals("int", map("serial", pg, my))
    assertEquals("bigint", map("int8", pg, my))
    assertEquals("longtext", map("text", pg, my))
    assertEquals("longtext", map("varchar", pg, my))
    assertEquals("datetime(6)", map("timestamptz", pg, my))
    assertEquals("char(36)", map("uuid", pg, my))
    assertEquals("json", map("jsonb", pg, my))
    assertEquals("longblob", map("bytea", pg, my))
    assertEquals("decimal(38,10)", map("numeric", pg, my))
    assertEquals("longtext", map("_int4", pg, my))

    assertEquals("INTEGER", map("int4", pg, lite))
    assertEquals("NUMERIC", map("numeric(10,2)", pg, lite))
    assertEquals("DATETIME", map("timestamp", pg, lite))
    assertEquals("BLOB", map("bytea", pg, lite))
    assertEquals("TEXT", map("jsonb", pg, lite))
    assertEquals("VARCHAR(40)", map("varchar(40)", pg, lite))
    assertEquals("BOOLEAN", map("bool", pg, lite))

    assertEquals("bigint", map("INTEGER", lite, pg))
    assertEquals("text", map("", lite, pg))
    assertEquals("double precision", map("REAL", lite, pg))
    assertEquals("varchar(20)", map("VARCHAR(20)", lite, pg))
    assertEquals("numeric", map("NUMERIC", lite, pg))

    assertEquals("NUMBER(10)", map("integer", pg, ora))
    assertEquals("VARCHAR2(40 CHAR)", map("varchar(40)", pg, ora))
    assertEquals("CLOB", map("text", pg, ora))
    assertEquals("TIMESTAMP WITH TIME ZONE", map("timestamptz", pg, ora))
    assertEquals("integer", map("NUMBER(9)", ora, pg))
    assertEquals("bigint", map("NUMBER(10)", ora, pg))
    assertEquals("numeric(10,2)", map("NUMBER(10,2)", ora, pg))
    assertEquals("timestamp", map("DATE", ora, pg))
    assertEquals("timestamptz", map("TIMESTAMP(6) WITH TIME ZONE", ora, pg))
    assertEquals("varchar(30)", map("VARCHAR2(30)", ora, pg))

    assertEquals("nvarchar(max)", map("text", pg, ms))
    assertEquals("bit", map("boolean", pg, ms))
    assertEquals("datetime2", map("timestamp", pg, ms))
    assertEquals("uniqueidentifier", map("uuid", pg, ms))
    assertEquals("text", map("nvarchar(max)", ms, pg))
    assertEquals("boolean", map("bit", ms, pg))
    assertEquals("smallint", map("tinyint", ms, pg))
    assertEquals("timestamptz", map("datetimeoffset", ms, pg))

    // The same dialect keeps the type text.
    assertEquals("mediumint unsigned", map("mediumint unsigned", my, my))
    assertEquals(GenericKind.OTHER, TypeMapping.parse("mood", pg).kind)
    assertEquals("longtext", map("mood", pg, my))
  }

  fun `test column defaults and identity between dialects`() {
    val pg = JdbcDialect.POSTGRESQL
    val my = JdbcDialect.MYSQL
    val serial = TypeMapping.mapColumn(ColumnDef("id", "serial", nullable = false, primaryKey = true), pg, my)
    assertEquals(ColumnDef("id", "int", nullable = false, primaryKey = true, autoIncrement = true), serial)
    assertEquals("'new'", TypeMapping.mapDefault("'new'::character varying", GenericKind.VARCHAR, my))
    assertEquals("1", TypeMapping.mapDefault("true", GenericKind.BOOLEAN, my))
    assertEquals("true", TypeMapping.mapDefault("1", GenericKind.BOOLEAN, pg))
    assertEquals("CURRENT_TIMESTAMP", TypeMapping.mapDefault("now()", GenericKind.TIMESTAMP, my))
    assertNull(TypeMapping.mapDefault("gen_random_uuid()", GenericKind.UUID, my))
    assertNull(TypeMapping.mapDefault("'x'", GenericKind.TEXT, my))
    assertEquals("0", TypeMapping.mapDefault("0", GenericKind.INTEGER, pg))
    // The same dialect drops a sequence default, which names a sequence of the source schema.
    val sequence = TypeMapping.mapColumn(ColumnDef("id", "int4", default = "nextval('a_id_seq'::regclass)"), pg, pg)
    assertNull(sequence.default)
    assertTrue(sequence.autoIncrement)

    val table = TableDef(
      "orders", "src",
      listOf(ColumnDef("id", "int", primaryKey = true), ColumnDef("customer", "int")),
      listOf(ForeignKeyDef("fk_c", listOf("customer"), "src", "customers", listOf("id")), ForeignKeyDef("fk_x", listOf("customer"), "src", "other", listOf("id"))),
      listOf(IndexDef("by_customer", listOf("customer"))),
    )
    val mapped = TypeMapping.mapTable(table, my, pg, "public", setOf("customers"))
    assertEquals("public", mapped.schema)
    assertEquals(listOf(ForeignKeyDef(null, listOf("customer"), "public", "customers", listOf("id"))), mapped.foreignKeys)
    assertEquals(listOf("orders_by_customer"), mapped.indexes.map { it.name })
    assertEquals(listOf("integer", "integer"), mapped.columns.map { it.type })
  }

  fun `test order by foreign keys`() {
    fun table(name: String, vararg refs: String) = TableDef(name, columns = listOf(ColumnDef("id", "int")),
                                                            foreignKeys = refs.map { ForeignKeyDef(null, listOf("id"), null, it, listOf("id")) })
    val order = TransferOrder.sort(listOf(table("a_items", "orders", "products"), table("orders", "customers"), table("customers"), table("products"),
                                          table("self", "self"), table("cycle1", "cycle2"), table("cycle2", "cycle1"), table("ext", "missing")))
    val names = order.map { it.name }
    assertEquals(8, names.size)
    assertTrue(names.indexOf("customers") < names.indexOf("orders"))
    assertTrue(names.indexOf("orders") < names.indexOf("a_items"))
    assertTrue(names.indexOf("products") < names.indexOf("a_items"))
    assertEquals(setOf("cycle1", "cycle2"), names.filter { it.startsWith("cycle") }.toSet())
  }

  fun `test insert and upsert SQL for each dialect`() {
    val columns = listOf("id", "name", "total")
    assertEquals("INSERT INTO t (\"id\", \"name\", \"total\") VALUES (?, ?, CAST(? AS jsonb))",
                 InsertSql(JdbcDialect.POSTGRESQL).insert("t", columns, listOf("?", "?", "CAST(? AS jsonb)")))
    assertEquals("INSERT INTO t (\"id\", \"name\", \"total\") VALUES (?, ?, ?) ON CONFLICT (\"id\") DO UPDATE SET \"name\" = EXCLUDED.\"name\", \"total\" = EXCLUDED.\"total\"",
                 InsertSql(JdbcDialect.POSTGRESQL).upsert("t", columns, listOf("id")))
    assertEquals("INSERT INTO t (\"id\") VALUES (?) ON CONFLICT (\"id\") DO NOTHING", InsertSql(JdbcDialect.SQLITE).upsert("t", listOf("id"), listOf("id")))
    assertEquals("INSERT INTO t (`id`, `name`, `total`) VALUES (?, ?, ?) ON DUPLICATE KEY UPDATE `name` = VALUES(`name`), `total` = VALUES(`total`)",
                 InsertSql(JdbcDialect.MYSQL).upsert("t", columns, listOf("id")))
    assertEquals("MERGE INTO t d USING (SELECT ? AS \"id\", ? AS \"name\", ? AS \"total\" FROM dual) s ON (d.\"id\" = s.\"id\") " +
                 "WHEN MATCHED THEN UPDATE SET d.\"name\" = s.\"name\", d.\"total\" = s.\"total\" " +
                 "WHEN NOT MATCHED THEN INSERT (\"id\", \"name\", \"total\") VALUES (s.\"id\", s.\"name\", s.\"total\")",
                 InsertSql(JdbcDialect.ORACLE).upsert("t", columns, listOf("id")))
    assertEquals("MERGE INTO t AS d USING (VALUES (?, ?, ?)) AS s ([id], [name], [total]) ON d.[id] = s.[id] " +
                 "WHEN MATCHED THEN UPDATE SET d.[name] = s.[name], d.[total] = s.[total] " +
                 "WHEN NOT MATCHED THEN INSERT ([id], [name], [total]) VALUES (s.[id], s.[name], s.[total]);",
                 InsertSql(JdbcDialect.SQLSERVER).upsert("t", columns, listOf("id")))
  }

  fun `test saved tasks keep the settings`() {
    val spec = TransferSpec("a", "b", mapOf("schema" to "public"), mapOf("catalog" to "shop"), listOf("orders"), mode = LoadMode.UPSERT,
                            batchSize = 50, onError = ErrorMode.KEEP, dropExisting = true)
    val json = TransferTasks.encode(SavedTransfer("nightly", spec))
    assertEquals(SavedTransfer("nightly", spec), TransferTasks.decode(json))
    // An old task without the newer fields gets the defaults.
    val old = TransferTasks.decode("""{"name":"old","spec":{"sourceId":"a","targetId":"b"}}""")!!
    assertEquals(TransferSpec("a", "b"), old.spec)
    assertNull(TransferTasks.decode("not json"))
    val tasks = TransferTasks()
    tasks.save(SavedTransfer("nightly", spec))
    tasks.save(SavedTransfer("nightly", spec.copy(batchSize = 10)))
    assertEquals(listOf(10), tasks.all.map { it.spec.batchSize })
    tasks.remove("nightly")
    assertTrue(tasks.all.isEmpty())
  }

  fun `test transfer families`() {
    assertTrue(Transfers.compatible(DataKind.MYSQL, DataKind.POSTGRESQL))
    assertTrue(Transfers.compatible(DataKind.POSTGRESQL, DataKind.MONGODB))
    assertTrue(Transfers.compatible(DataKind.MONGODB, DataKind.SQLITE))
    assertTrue(Transfers.compatible(DataKind.REDIS, DataKind.REDIS))
    assertFalse(Transfers.compatible(DataKind.REDIS, DataKind.POSTGRESQL))
    assertFalse(Transfers.compatible(DataKind.KAFKA, DataKind.KAFKA))
  }

  fun `test infer a SQL table from documents`() {
    val documents = listOf(
      BsonDocument.parse("""{"_id": {"${'$'}oid": "65a1b2c3d4e5f60718293a4b"}, "name": "ada", "n": 1, "tags": [1], "at": {"${'$'}date": "2026-01-02T03:04:05Z"}}"""),
      BsonDocument.parse("""{"_id": 7, "name": "bob", "n": {"${'$'}numberLong": "5000000000"}, "ok": true, "price": 1.5}"""),
    )
    sqlite().use { session ->
      val table = MongoTransfer.inferTable(documents, "people", null, session.jdbc()!!)
      assertEquals(listOf("_id" to "VARCHAR(64)", "name" to "TEXT", "n" to "INTEGER", "tags" to "TEXT", "at" to "DATETIME", "ok" to "BOOLEAN", "price" to "REAL"),
                   table.columns.map { it.name to it.type })
      assertEquals(listOf("_id"), table.primaryKey)
    }
    assertEquals(GenericKind.BIGINT, MongoTransfer.merge(GenericKind.INTEGER, GenericKind.BIGINT))
    assertEquals(GenericKind.DOUBLE, MongoTransfer.merge(GenericKind.INTEGER, GenericKind.DOUBLE))
    assertEquals(GenericKind.TEXT, MongoTransfer.merge(GenericKind.BOOLEAN, GenericKind.DOUBLE))
  }

  fun `test SQLite to SQLite copy, upsert, truncate, keep on error and a read-only target`() {
    sqlite().use { source ->
      sqlite().use { target ->
        TransferScenario.fillShop(source, JdbcDialect.SQLITE)
        val spec = TransferSpec("s", "t", batchSize = 2)
        val first = Transfers.run(spec, source, target, null)
        assertEquals(TransferActions.summaryText(first), emptyList<String>(), first.failed.map { it.error })
        assertEquals(listOf("customers", "orders"), first.items.map { it.name })
        TransferScenario.checkShop(target)
        // A second append of the same rows breaks the primary key. The table keeps its rows.
        val again = Transfers.run(spec.copy(objects = listOf("customers")), source, target, null)
        assertEquals(1, again.failed.size)
        assertEquals("3", cell(target, "SELECT COUNT(*) FROM customers"))
        source.execute("UPDATE customers SET name = 'Ada L.' WHERE id = 1")
        val upsert = Transfers.run(spec.copy(mode = LoadMode.UPSERT), source, target, null)
        assertTrue(upsert.failed.isEmpty())
        assertEquals("Ada L.", cell(target, "SELECT name FROM customers WHERE id = 1"))
        target.execute("INSERT INTO orders (id, customer, total) VALUES (99, 1, 1)")
        val truncate = Transfers.run(spec.copy(mode = LoadMode.TRUNCATE), source, target, null)
        assertTrue(truncate.failed.isEmpty())
        assertEquals("4", cell(target, "SELECT COUNT(*) FROM orders"))
        // With KEEP, the batches before the error stay.
        target.execute("DELETE FROM customers WHERE id = 3")
        target.execute("INSERT INTO customers (id, name) VALUES (3, 'conflict')")
        target.execute("DELETE FROM customers WHERE id < 3")
        val kept = Transfers.run(spec.copy(objects = listOf("customers"), onError = ErrorMode.KEEP, batchSize = 1), source, target, null)
        assertEquals(2L, kept.items.single().rows)
        assertEquals("3", cell(target, "SELECT COUNT(*) FROM customers"))
        val readOnly = ConnectionConfig().apply { name = "prod"; connectionType = ConnectionType.PROD; this.readOnly = true }
        assertTrue(runCatching { Transfers.run(spec, source, target, readOnly) }.isFailure)
      }
    }
  }

  fun `test dump to a SQL file and load it`() {
    sqlite().use { source ->
      TransferScenario.fillShop(source, JdbcDialect.SQLITE)
      val text = StringWriter().also { SqlDump(source.jdbc()!!, emptyMap(), emptyList()).write(it) }.toString()
      assertTrue(text, text.contains("CREATE TABLE \"customers\""))
      assertTrue(text, text.indexOf("CREATE TABLE \"customers\"") < text.indexOf("CREATE TABLE \"orders\""))
      assertTrue(text, text.contains("INSERT INTO \"orders\""))
      sqlite().use { target ->
        val loaded = SqlDump.load(target.jdbc()!!, text)
        assertTrue(loaded.failed.isEmpty())
        TransferScenario.checkShop(target)
      }
      val pg = StringWriter().also { SqlDump(source.jdbc()!!, emptyMap(), listOf("customers"), JdbcDialect.POSTGRESQL).write(it) }.toString()
      assertTrue(pg, pg.contains("\"vip\" boolean"))
      assertTrue(pg, pg.contains("TRUE") && pg.contains("decode('0102', 'hex')"))
    }
  }

  private fun sqlite(): DataSession {
    val file = Files.createTempFile("restudio-transfer", ".db")
    return ConnectionConfig().apply { kind = DataKind.SQLITE; this.file = file.toString() }.let { it.kind.adapter().connect(it, null) }
  }

  private fun cell(session: DataSession, sql: String): String? = (session.execute(sql) as QueryResult.Table).rows.single().single()
}
