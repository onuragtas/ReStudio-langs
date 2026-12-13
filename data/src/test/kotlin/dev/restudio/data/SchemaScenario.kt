package dev.restudio.data

import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.schema.ColumnDef
import dev.restudio.data.schema.DdlGenerator
import dev.restudio.data.schema.ForeignKeyDef
import dev.restudio.data.schema.IndexDef
import dev.restudio.data.schema.SchemaDdl
import dev.restudio.data.schema.SchemaDiff
import dev.restudio.data.schema.SchemaObjects
import dev.restudio.data.schema.SchemaReader
import dev.restudio.data.schema.TableDef
import dev.restudio.data.schema.jdbc
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertTrue

/**
 * The schema tools against a real database: create two tables with a foreign key, an index and comments, read them
 * back, show their DDL, change them with ALTER, compare the schema with a second schema, run the migration, and drop
 * the tables.
 */
object SchemaScenario {
  /**
   * [path] is the tree path of the schema or the database of the test. [other] is the path of a second, empty schema
   * for the comparison, or null to skip the comparison.
   */
  fun check(session: DataSession, path: Map<String, String>, other: Map<String, String>?, intType: String, textType: String) {
    val jdbc = session.jdbc()!!
    val dialect = jdbc.dialect
    val generator = DdlGenerator(dialect)
    val reader = SchemaReader(jdbc)
    val schema = reader.qualifier(path)
    val commented = dialect == JdbcDialect.POSTGRESQL || dialect == JdbcDialect.MYSQL
    val customers = TableDef(
      "sc_customers", schema,
      listOf(
        ColumnDef("id", intType, nullable = false, primaryKey = true),
        ColumnDef("name", "$textType(40)", nullable = false, comment = "the name".takeIf { commented }),
        ColumnDef("note", "$textType(20)", default = "'x'"),
      ),
      comment = "Our customers".takeIf { commented },
    )
    val orders = TableDef(
      "sc_orders", schema,
      listOf(
        ColumnDef("id", intType, nullable = false, primaryKey = true),
        ColumnDef("customer_id", intType),
        ColumnDef("total", "decimal(10,2)"),
      ),
      foreignKeys = listOf(ForeignKeyDef("fk_sc_orders_customer", listOf("customer_id"), schema, "sc_customers", listOf("id"), "CASCADE")),
      indexes = listOf(IndexDef("idx_sc_orders_customer", listOf("customer_id"))),
    )
    run(session, generator.createTable(customers).statements + generator.createTable(orders).statements)
    session.execute("INSERT INTO ${generator.qualified(customers)} (id, name) VALUES (1, 'ada')")

    // The reader gives the tables back as they were made.
    val readOrders = reader.table(path + (JdbcSession.TABLE to "sc_orders"))
    assertEquals(listOf("id", "customer_id", "total"), readOrders.columns.map { it.name })
    assertEquals(listOf("id"), readOrders.primaryKey)
    assertEquals("sc_customers", readOrders.foreignKeys.single().refTable)
    assertEquals(listOf("customer_id"), readOrders.foreignKeys.single().columns)
    assertEquals("CASCADE", readOrders.foreignKeys.single().onDelete)
    assertEquals(listOf("idx_sc_orders_customer"), readOrders.indexes.map { it.name })
    val readCustomers = reader.table(path + (JdbcSession.TABLE to "sc_customers"))
    assertTrue(readCustomers.column("note")!!.default.orEmpty(), readCustomers.column("note")!!.default.orEmpty().contains("x"))
    assertTrue(!readCustomers.column("name")!!.nullable)
    if (commented) {
      assertEquals("Our customers", readCustomers.comment)
      assertEquals("the name", readCustomers.column("name")!!.comment)
    }

    // The tree shows the index, and the DDL of the table and the index names them.
    val tableNode = DataNode(NodeKind.TABLE, "sc_orders", path + (JdbcSession.TYPE to "TABLE") + (JdbcSession.TABLE to "sc_orders"))
    val folder = session.children(folderParent(session, path)).single { it.name == "indexes" }
    val indexNode = session.children(folder).first { it.name == "idx_sc_orders_customer" }
    val ddl = SchemaDdl(jdbc)
    assertTrue(ddl.ddl(tableNode), ddl.ddl(tableNode).contains("sc_orders"))
    assertTrue(ddl.ddl(indexNode), ddl.ddl(indexNode).contains("idx_sc_orders_customer"))
    if (commented) {
      // The tree shows the table comment as the tooltip.
      val tables = session.children(session.children(folderParent(session, path)).single { it.name == "tables" })
      assertEquals("Our customers", tables.single { it.name == "sc_customers" }.comment)
    }

    // ALTER: add a column, rename a column, change a type, drop a column, add an index.
    val changed = readOrders.copy(
      columns = readOrders.columns.map { if (it.name == "total") it.copy(name = "amount", type = "decimal(12,2)") else it } +
                ColumnDef("status", "$textType(10)", default = "'new'"),
      indexes = readOrders.indexes + IndexDef("idx_sc_orders_status", listOf("status")),
    )
    val alter = generator.alter(readOrders, changed, mapOf("amount" to "total"))
    if (dialect != JdbcDialect.SQLITE) assertTrue(alter.warnings.toString(), alter.warnings.isEmpty())
    run(session, alter.statements)
    run(session, generator.alter(readCustomers, readCustomers.copy(columns = readCustomers.columns.filter { it.name != "note" })).statements)
    val after = reader.table(path + (JdbcSession.TABLE to "sc_orders"))
    assertEquals(listOf("id", "customer_id", "amount", "status"), after.columns.map { it.name })
    if (dialect != JdbcDialect.SQLITE) assertTrue(after.column("amount")!!.type, after.column("amount")!!.type.contains("12"))
    assertEquals(listOf("idx_sc_orders_customer", "idx_sc_orders_status"), after.indexes.map { it.name })
    assertEquals(listOf("id", "name"), reader.table(path + (JdbcSession.TABLE to "sc_customers")).columns.map { it.name })

    // The comparison with an empty schema finds both tables. The migration makes the other schema equal.
    if (other != null) {
      val source = reader.tables(path).filter { it.name.startsWith("sc_") }
      val target = reader.tables(other)
      assertEquals(2, SchemaDiff.compare(source, target).size)
      run(session, SchemaDiff.migration(source, target, generator, reader.qualifier(other), dropExtra = false).statements)
      val copied = reader.tables(other)
      assertEquals(SchemaDiff.compare(source, copied).joinToString("\n") { it.text() }, 0, SchemaDiff.compare(source, copied).size)
      // A new column in the source gives one ALTER in the migration.
      val wider = source.map { if (it.name == "sc_customers") it.copy(columns = it.columns + ColumnDef("email", "$textType(80)")) else it }
      val migration = SchemaDiff.migration(wider, copied, generator, reader.qualifier(other), dropExtra = false)
      assertEquals(1, migration.statements.size)
      run(session, migration.statements)
      assertEquals(0, SchemaDiff.compare(wider, reader.tables(other)).size)
      copied.reversed().forEach { session.execute(generator.dropTable(it.schema, it.name, view = false)) }
    }

    // Truncate and drop.
    session.execute("INSERT INTO ${generator.qualified(orders)} (id, customer_id, amount) VALUES (1, 1, 2.5)")
    session.execute(generator.truncate(schema, "sc_orders"))
    assertEquals("0", ((session.execute("SELECT COUNT(*) FROM ${generator.qualified(orders)}") as QueryResult.Table).rows.single().single()))
    // MySQL keeps the index of a foreign key, so the test drops the other index.
    val statusIndex = session.children(folder).first { it.name == "idx_sc_orders_status" }
    session.execute(ddl.dropSql(statusIndex)!!)
    assertEquals(listOf("idx_sc_orders_customer"), reader.table(path + (JdbcSession.TABLE to "sc_orders")).indexes.map { it.name })
    session.execute(ddl.dropSql(tableNode)!!)
    session.execute(generator.dropTable(schema, "sc_customers", view = false))
    assertTrue(reader.tableNames(path).none { it.startsWith("sc_") })
  }

  /** The tree node whose children are the folders of [path]: the schema or the database, or null for SQLite. */
  private fun folderParent(session: DataSession, path: Map<String, String>): DataNode? {
    if (path.isEmpty()) return null
    val name = path[JdbcSession.SCHEMA] ?: path[JdbcSession.CATALOG]
    return session.children(null).single { it.name == name && it.kind != NodeKind.FOLDER }
  }

  private fun run(session: DataSession, statements: List<String>) = statements.forEach { session.execute(it) }

  /** True when [session] lists the folders of the schema objects for [path]. */
  fun hasObjectFolders(session: DataSession, path: Map<String, String>): Boolean =
    session.children(folderParent(session, path)).any { SchemaObjects.isObjectFolder(it) }
}
