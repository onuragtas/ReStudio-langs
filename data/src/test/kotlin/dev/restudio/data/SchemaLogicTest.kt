package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.schema.ColumnDef
import dev.restudio.data.schema.DdlGenerator
import dev.restudio.data.schema.ErModel
import dev.restudio.data.schema.ForeignKeyDef
import dev.restudio.data.schema.IndexDef
import dev.restudio.data.schema.SchemaActions
import dev.restudio.data.schema.SchemaDiff
import dev.restudio.data.schema.SchemaDifference
import dev.restudio.data.schema.TableDef
import dev.restudio.data.search.DataObjectMatcher
import dev.restudio.data.search.IndexedObject
import java.awt.Dimension

/** The DDL generator of each dialect, the schema comparison and the ER diagram layout, without a database. */
class SchemaLogicTest : BasePlatformTestCase() {
  private fun table(schema: String?, type: String = "integer", text: String = "varchar(40)") = TableDef(
    "t", schema,
    listOf(ColumnDef("id", type, nullable = false, primaryKey = true), ColumnDef("name", text, nullable = false, comment = "n")),
    comment = "c",
  )

  fun `test create table in PostgreSQL`() {
    val script = DdlGenerator(JdbcDialect.POSTGRESQL).createTable(table("public").copy(
      foreignKeys = listOf(ForeignKeyDef("fk", listOf("name"), "public", "names", listOf("name"), "CASCADE")),
      indexes = listOf(IndexDef("idx_t_name", listOf("name"), unique = true)),
    ))
    assertEquals(listOf(
      "CREATE TABLE \"public\".\"t\" (\n  \"id\" integer NOT NULL,\n  \"name\" varchar(40) NOT NULL,\n  PRIMARY KEY (\"id\"),\n" +
      "  CONSTRAINT \"fk\" FOREIGN KEY (\"name\") REFERENCES \"public\".\"names\" (\"name\") ON DELETE CASCADE\n)",
      "CREATE UNIQUE INDEX \"idx_t_name\" ON \"public\".\"t\" (\"name\")",
      "COMMENT ON TABLE \"public\".\"t\" IS 'c'",
      "COMMENT ON COLUMN \"public\".\"t\".\"name\" IS 'n'",
    ), script.statements)
    assertTrue(script.text().endsWith("IS 'n';\n"))
  }

  fun `test create table in MySQL, SQL Server, Oracle and SQLite`() {
    assertEquals(listOf("CREATE TABLE `shop`.`t` (\n  `id` int NOT NULL,\n  `name` varchar(40) NOT NULL COMMENT 'n',\n  PRIMARY KEY (`id`)\n) COMMENT = 'c'"),
                 DdlGenerator(JdbcDialect.MYSQL).createTable(table("shop", "int")).statements)
    val server = DdlGenerator(JdbcDialect.SQLSERVER).createTable(table("dbo", "int", "nvarchar(40)").copy(
      columns = listOf(ColumnDef("id", "int", nullable = false, primaryKey = true, autoIncrement = true), ColumnDef("o'k", "nvarchar(9)", default = "N'x'")),
    ))
    assertEquals("CREATE TABLE [dbo].[t] (\n  [id] int IDENTITY(1,1) NOT NULL,\n  [o'k] nvarchar(9) DEFAULT N'x' NULL,\n  PRIMARY KEY ([id])\n)", server.statements[0])
    assertEquals(1, server.warnings.size)
    val oracle = DdlGenerator(JdbcDialect.ORACLE).createTable(table("APP", "NUMBER(10)", "VARCHAR2(40)").copy(indexes = listOf(IndexDef("I1", listOf("name")))))
    assertEquals("CREATE INDEX \"APP\".\"I1\" ON \"APP\".\"t\" (\"name\")", oracle.statements[1])
    assertEquals("COMMENT ON TABLE \"APP\".\"t\" IS 'c'", oracle.statements[2])
    val sqlite = DdlGenerator(JdbcDialect.SQLITE).createTable(table(null, "INTEGER", "TEXT"))
    assertEquals(1, sqlite.statements.size)
    assertTrue(sqlite.statements[0].startsWith("CREATE TABLE \"t\" ("))
  }

  /** The old table has id, a and b; the new one renames a to c with a new type, drops b and adds d. */
  private fun alter(dialect: JdbcDialect, schema: String?, int: String, text: String): Pair<List<String>, List<String>> {
    val old = TableDef("t", schema, listOf(ColumnDef("id", int, nullable = false, primaryKey = true), ColumnDef("a", text), ColumnDef("b", int)))
    val new = TableDef("t", schema, listOf(ColumnDef("id", int, nullable = false, primaryKey = true), ColumnDef("c", "varchar(9)"),
                                           ColumnDef("d", "varchar(5)", nullable = false, default = "'z'")))
    val script = DdlGenerator(dialect).alter(old, new, mapOf("c" to "a"))
    return script.statements to script.warnings
  }

  fun `test alter table in each dialect`() {
    assertEquals(listOf(
      "ALTER TABLE \"public\".\"t\" RENAME COLUMN \"a\" TO \"c\"",
      "ALTER TABLE \"public\".\"t\" DROP COLUMN \"b\"",
      "ALTER TABLE \"public\".\"t\" ADD COLUMN \"d\" varchar(5) DEFAULT 'z' NOT NULL",
      "ALTER TABLE \"public\".\"t\" ALTER COLUMN \"c\" TYPE varchar(9)",
    ), alter(JdbcDialect.POSTGRESQL, "public", "integer", "text").first)
    assertEquals(listOf(
      "ALTER TABLE `shop`.`t` RENAME COLUMN `a` TO `c`",
      "ALTER TABLE `shop`.`t` DROP COLUMN `b`",
      "ALTER TABLE `shop`.`t` ADD COLUMN `d` varchar(5) DEFAULT 'z' NOT NULL",
      "ALTER TABLE `shop`.`t` MODIFY COLUMN `c` varchar(9)",
    ), alter(JdbcDialect.MYSQL, "shop", "int", "text").first)
    assertEquals(listOf(
      "ALTER TABLE \"APP\".\"t\" RENAME COLUMN \"a\" TO \"c\"",
      "ALTER TABLE \"APP\".\"t\" DROP COLUMN \"b\"",
      "ALTER TABLE \"APP\".\"t\" ADD (\"d\" varchar(5) DEFAULT 'z' NOT NULL)",
      "ALTER TABLE \"APP\".\"t\" MODIFY (\"c\" varchar(9))",
    ), alter(JdbcDialect.ORACLE, "APP", "NUMBER", "CLOB").first)
    assertEquals(listOf(
      "EXEC sp_rename N'dbo.t.a', N'c', 'COLUMN'",
      "ALTER TABLE [dbo].[t] DROP COLUMN [b]",
      "ALTER TABLE [dbo].[t] ADD [d] varchar(5) DEFAULT 'z' NOT NULL",
      "ALTER TABLE [dbo].[t] ALTER COLUMN [c] varchar(9) NULL",
    ), alter(JdbcDialect.SQLSERVER, "dbo", "int", "nvarchar(max)").first)
    val (sqlite, warnings) = alter(JdbcDialect.SQLITE, null, "INTEGER", "TEXT")
    assertEquals(listOf("ALTER TABLE \"t\" RENAME COLUMN \"a\" TO \"c\"", "ALTER TABLE \"t\" DROP COLUMN \"b\"",
                        "ALTER TABLE \"t\" ADD COLUMN \"d\" varchar(5) DEFAULT 'z' NOT NULL"), sqlite)
    assertEquals(1, warnings.size)
  }

  fun `test alter of keys, indexes, nulls, defaults and comments`() {
    val old = TableDef("t", "public", listOf(ColumnDef("id", "integer", nullable = false, primaryKey = true), ColumnDef("a", "text", default = "'x'")),
                       indexes = listOf(IndexDef("i1", listOf("a"))), primaryKeyName = "t_pkey", comment = "old")
    val new = old.copy(
      columns = listOf(ColumnDef("id", "integer", nullable = false, primaryKey = true), ColumnDef("a", "text", nullable = false, primaryKey = true, comment = "A")),
      indexes = listOf(IndexDef("i2", listOf("a"), unique = true)),
      foreignKeys = listOf(ForeignKeyDef("fk", listOf("a"), "public", "other", listOf("name"))),
      comment = null,
    )
    assertEquals(listOf(
      "DROP INDEX \"public\".\"i1\"",
      "ALTER TABLE \"public\".\"t\" DROP CONSTRAINT \"t_pkey\"",
      "ALTER TABLE \"public\".\"t\" ALTER COLUMN \"a\" SET NOT NULL",
      "ALTER TABLE \"public\".\"t\" ALTER COLUMN \"a\" DROP DEFAULT",
      "ALTER TABLE \"public\".\"t\" ADD PRIMARY KEY (\"id\", \"a\")",
      "ALTER TABLE \"public\".\"t\" ADD CONSTRAINT \"fk\" FOREIGN KEY (\"a\") REFERENCES \"public\".\"other\" (\"name\")",
      "CREATE UNIQUE INDEX \"i2\" ON \"public\".\"t\" (\"a\")",
      "COMMENT ON TABLE \"public\".\"t\" IS NULL",
      "COMMENT ON COLUMN \"public\".\"t\".\"a\" IS 'A'",
    ), DdlGenerator(JdbcDialect.POSTGRESQL).alter(old, new).statements)
    val mysql = DdlGenerator(JdbcDialect.MYSQL).alter(old.copy(schema = "shop"), new.copy(schema = "shop"))
    assertTrue(mysql.statements.toString(), "ALTER TABLE `shop`.`t` DROP PRIMARY KEY" in mysql.statements)
    assertTrue(mysql.statements.toString(), "ALTER TABLE `shop`.`t` COMMENT = ''" in mysql.statements)
    assertTrue(mysql.statements.toString(), "ALTER TABLE `shop`.`t` MODIFY COLUMN `a` text NOT NULL COMMENT 'A'" in mysql.statements)
    // No change gives no statement.
    assertEquals(emptyList<String>(), DdlGenerator(JdbcDialect.POSTGRESQL).alter(old, old).statements)
    // A rename of the table goes first; the other statements use the new name.
    assertEquals(listOf("ALTER TABLE \"public\".\"t\" RENAME TO \"u\""), DdlGenerator(JdbcDialect.POSTGRESQL).alter(old, old.copy(name = "u")).statements)
    assertEquals("TRUNCATE TABLE `shop`.`t`", DdlGenerator(JdbcDialect.MYSQL).truncate("shop", "t"))
    assertEquals("DELETE FROM \"t\"", DdlGenerator(JdbcDialect.SQLITE).truncate(null, "t"))
    assertEquals("DROP VIEW [dbo].[v]", DdlGenerator(JdbcDialect.SQLSERVER).dropTable("dbo", "v", view = true))
    assertEquals("DROP INDEX `i` ON `shop`.`t`", DdlGenerator(JdbcDialect.MYSQL).dropIndex(TableDef("t", "shop"), "i"))
  }

  fun `test schema comparison and migration`() {
    val parent = TableDef("parent", "a", listOf(ColumnDef("id", "integer", nullable = false, primaryKey = true)))
    val child = TableDef("child", "a", listOf(ColumnDef("id", "integer", nullable = false, primaryKey = true), ColumnDef("p", "integer")),
                         foreignKeys = listOf(ForeignKeyDef("fk", listOf("p"), "a", "parent", listOf("id"))))
    val t1 = TableDef("t1", "a", listOf(ColumnDef("id", "integer", nullable = false, primaryKey = true), ColumnDef("x", "text")))
    val targetT1 = TableDef("T1", "b", listOf(ColumnDef("id", "INTEGER", nullable = false, primaryKey = true), ColumnDef("x", "varchar(9)"), ColumnDef("y", "int")))
    val extra = TableDef("old", "b", listOf(ColumnDef("id", "integer")))
    val diff = SchemaDiff.compare(listOf(child, parent, t1), listOf(targetT1, extra))
    assertEquals(listOf(SchemaDifference.Kind.TABLE_MISSING, SchemaDifference.Kind.TABLE_MISSING, SchemaDifference.Kind.COLUMN_CHANGED,
                        SchemaDifference.Kind.COLUMN_EXTRA, SchemaDifference.Kind.TABLE_EXTRA), diff.map { it.kind })
    val script = SchemaDiff.migration(listOf(child, parent, t1), listOf(targetT1, extra), DdlGenerator(JdbcDialect.POSTGRESQL), "b", dropExtra = true).statements
    // The parent comes before the child, and the key of the child points to the target schema.
    assertTrue(script[0], script[0].startsWith("CREATE TABLE \"b\".\"parent\""))
    assertTrue(script[1], script[1].contains("REFERENCES \"b\".\"parent\""))
    assertEquals(listOf("ALTER TABLE \"b\".\"T1\" DROP COLUMN \"y\"", "ALTER TABLE \"b\".\"T1\" ALTER COLUMN \"x\" TYPE text", "DROP TABLE \"b\".\"old\""),
                 script.drop(2))
    // Equal schemas with other schema names have no differences.
    assertEquals(0, SchemaDiff.compare(listOf(parent, child), listOf(parent.copy(schema = "b"), child.copy(schema = "b", foreignKeys = child.foreignKeys.map {
      it.copy(refSchema = "b", name = "other_name")
    }))).size)
    assertFalse(diff.first().text().isBlank())
  }

  fun `test ER diagram layers, layout and exports`() {
    val customers = TableDef("customers", null, listOf(ColumnDef("id", "int", primaryKey = true)))
    val orders = TableDef("orders", null, listOf(ColumnDef("id", "int", primaryKey = true), ColumnDef("customer_id", "int")),
                          foreignKeys = listOf(ForeignKeyDef(null, listOf("customer_id"), null, "customers", listOf("id"))))
    val lines = TableDef("lines", null, listOf(ColumnDef("order_id", "int")), foreignKeys = listOf(ForeignKeyDef(null, listOf("order_id"), null, "orders", listOf("id"))))
    val tables = listOf(lines, orders, customers)
    assertEquals(mapOf("customers" to 0, "orders" to 1, "lines" to 2), ErModel.layers(tables))
    val boxes = ErModel.layout(tables) { Dimension(100, 50) }
    assertTrue(boxes.getValue("customers").x < boxes.getValue("orders").x)
    assertTrue(boxes.getValue("orders").x < boxes.getValue("lines").x)
    val line = ErModel.lines(tables, boxes, 20).first { it.first.y == boxes.getValue("orders").y + 20 * 2 + 10 }
    assertEquals(boxes.getValue("orders").x, line.first.x)
    assertEquals(boxes.getValue("customers").x + 100, line.second.x)
    val dbml = ErModel.dbml(tables)
    assertTrue(dbml, dbml.contains("Table orders {\n  id int [pk]\n  customer_id int\n}"))
    assertTrue(dbml, dbml.contains("Ref: orders.customer_id > customers.id"))
    val svg = ErModel.svg(tables, boxes, 20)
    assertTrue(svg.startsWith("<svg"))
    assertTrue(svg.contains(">customers</text>"))
    assertEquals(3, Regex("<line ").findAll(svg).count() + 1)
    // A cycle of keys does not loop.
    val a = TableDef("a", null, foreignKeys = listOf(ForeignKeyDef(null, listOf("x"), null, "b", listOf("x"))))
    val b = TableDef("b", null, foreignKeys = listOf(ForeignKeyDef(null, listOf("x"), null, "a", listOf("x"))))
    assertEquals(2, ErModel.layers(listOf(a, b)).size)
  }

  fun `test partition template and comment search`() {
    val generator = DdlGenerator(JdbcDialect.POSTGRESQL)
    assertTrue(SchemaActions.partitionTemplate(generator, "public", "events", "RANGE (at)")
                 .endsWith("CREATE TABLE \"public\".\"events_part\" PARTITION OF \"public\".\"events\" FOR VALUES FROM ( /* from */ ) TO ( /* to */ );"))
    assertTrue(SchemaActions.partitionTemplate(generator, "public", "events", "LIST (kind)").contains("FOR VALUES IN ("))
    val item = IndexedObject(DataNode(NodeKind.TABLE, "customers", comment = "Loyal buyers"), emptyList())
    assertEquals(1, DataObjectMatcher.weight("loyal", item))
    assertNull(DataObjectMatcher.weight("nothing", item))
    assertTrue(DataObjectMatcher.weight("cust", item)!! > 1)
  }
}
