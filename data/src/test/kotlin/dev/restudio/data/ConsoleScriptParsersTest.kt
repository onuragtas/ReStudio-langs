package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.CompletionModel
import dev.restudio.data.completion.ConsoleCompletion
import dev.restudio.data.console.ExplainPlan
import dev.restudio.data.console.QueryHistory
import dev.restudio.data.console.QueryParameters
import dev.restudio.data.console.QueryParameters.Kind
import dev.restudio.data.console.ScriptItem
import dev.restudio.data.console.ScriptParser
import dev.restudio.data.console.ScriptRunner
import dev.restudio.data.console.SqlFormatter
import dev.restudio.data.model.DangerousStatements
import java.nio.file.Files

/** The parsers of the console: parameters, script commands, dangerous statements, the formatter and the plans. */
class ConsoleScriptParsersTest : BasePlatformTestCase() {
  fun `test finds the named, positional and variable parameters`() {
    val text = "SELECT * FROM t WHERE id = :id AND name = ? AND x::int > 1 AND y IN (?, ?) LIMIT \${max} -- :no ?\n" +
               "AND s = ':no' AND \"a:b\" = 1 AND j ? 'key' AND z := 2 AND w = \$\$ :no \$\$"
    val found = QueryParameters.find(text)
    assertEquals(listOf("id" to Kind.NAMED, "?1" to Kind.POSITIONAL, "?2" to Kind.POSITIONAL, "?3" to Kind.POSITIONAL, "max" to Kind.VARIABLE),
                 found.map { it.key to it.kind })
    val values = mapOf("id" to "7", "?1" to "'Ada'", "?2" to "1", "?3" to "2", "max" to "10")
    assertEquals("SELECT * FROM t WHERE id = 7 AND name = 'Ada' AND x::int > 1 AND y IN (1, 2) LIMIT 10 -- :no ?\n" +
                 "AND s = ':no' AND \"a:b\" = 1 AND j ? 'key' AND z := 2 AND w = \$\$ :no \$\$",
                 QueryParameters.substitute(text, found, values))
    assertEquals(listOf("?5"), QueryParameters.find("SELECT ?", firstPosition = 5).map { it.key })
  }

  fun `test quotes a typed value only when it needs quotes`() {
    assertEquals("42", QueryParameters.literal("42"))
    assertEquals("-1.5e3", QueryParameters.literal("-1.5e3"))
    assertEquals("NULL", QueryParameters.literal("NULL"))
    assertEquals("'it''s'", QueryParameters.literal("it's"))
    assertEquals("'x'", QueryParameters.literal("'x'"))
    assertEquals("'2026-12-13'", QueryParameters.literal("2026-12-13"))
  }

  fun `test parses the script commands`() {
    val items = ScriptParser.parse("@set id = 5\nSELECT 1;\nSELECT 'a;b'\n@SET name = 'x';\n@include common.sql\nUPDATE t SET a = \${id};")
    assertEquals(listOf(
      ScriptItem.SetVariable("id", "5"),
      ScriptItem.Statement("SELECT 1"),
      ScriptItem.Statement("SELECT 'a;b'"),
      ScriptItem.SetVariable("name", "'x'"),
      ScriptItem.Include("common.sql"),
      ScriptItem.Statement("UPDATE t SET a = \${id}"),
    ), items)
    val expanded = ScriptRunner.expand(items, { path -> if (path == "common.sql") "SELECT :k;\nSELECT ?" else error(path) })
    assertEquals(7, expanded.size)
    // A variable that an @set sets before needs no value; a positional parameter always needs one.
    assertEquals(listOf("k", "?1"), ScriptRunner.missing(expanded, emptySet()).map { it.key })
    assertEquals(listOf("?1"), ScriptRunner.missing(expanded, setOf("k")).map { it.key })
    assertTrue(runCatching { ScriptRunner.expand(listOf(ScriptItem.Include("self.sql")), { "@include self.sql" }) }.isFailure)
  }

  fun `test finds the dangerous statements`() {
    assertEquals(2, DangerousStatements.find("sql", "DELETE FROM orders; UPDATE orders SET a = 1;").size)
    assertTrue(DangerousStatements.find("sql", "DELETE FROM orders WHERE id = 1; UPDATE t SET a = 'where' WHERE id = 2").isEmpty())
    assertEquals(1, DangerousStatements.find("sql", "UPDATE t SET a = 'where'").size)
    assertEquals(1, DangerousStatements.find("sql", "-- WHERE\nDELETE FROM t").size)
    assertEquals(3, DangerousStatements.find("sql", "DROP TABLE t; TRUNCATE t; ALTER TABLE t DROP COLUMN c; ALTER TABLE t ADD c INT").size)
    assertTrue(DangerousStatements.find("sql", "SELECT * FROM drops").isEmpty())
    assertEquals(1, DangerousStatements.find("redis", "GET a\nflushdb").size)
    assertEquals(1, DangerousStatements.find("js", "db.orders.drop()").size)
    assertTrue(DangerousStatements.find("js", "db.orders.find()").isEmpty())
  }

  fun `test formats SQL`() {
    assertEquals(
      """
      SELECT a,
        COUNT(*) AS n
      FROM orders o
      LEFT JOIN customers c ON c.id = o.customer_id
        AND c.active = TRUE
      WHERE o.total BETWEEN 1 AND 10
        AND o.note = 'from where'
        OR o.id IN (
          SELECT id
          FROM x
        )
      GROUP BY a
      ORDER BY n DESC
      LIMIT 10;
      """.trimIndent(),
      SqlFormatter.format("select a, count(*) as n from orders o left join customers c on c.id = o.customer_id and c.active = true " +
                          "where o.total between 1 and 10 and o.note = 'from where' or o.id in (select id from x) group by a order by n desc limit 10;"),
    )
    assertEquals("UPDATE t\nSET a = 1,\n  b = COALESCE(b, 2)\nWHERE id = :id;", SqlFormatter.format("update t set a = 1, b = coalesce(b, 2) where id = :id;"))
    assertEquals("@set x = 1\nSELECT x::int -- note\nFROM t;", SqlFormatter.formatScript("@set x = 1\nselect x::int -- note\nfrom t;"))
    // The text of strings and quoted names does not change.
    assertEquals("SELECT \"Select\",\n  'select  x'\nFROM \"from\";", SqlFormatter.format("select \"Select\",   'select  x' from \"from\";"))
  }

  fun `test reads the PostgreSQL plan`() {
    val json = """[{"Plan": {"Node Type": "Hash Join", "Join Type": "Inner", "Total Cost": 100.0, "Plan Rows": 10, "Hash Cond": "(o.c = c.id)",
      "Actual Total Time": 8.0, "Actual Rows": 10, "Actual Loops": 1, "Plans": [
        {"Node Type": "Seq Scan", "Relation Name": "orders", "Alias": "o", "Total Cost": 80.0, "Plan Rows": 1000, "Actual Total Time": 6.0, "Actual Rows": 1000, "Actual Loops": 1},
        {"Node Type": "Index Scan", "Relation Name": "customers", "Alias": "c", "Index Name": "customers_pkey", "Total Cost": 5.0, "Plan Rows": 1, "Actual Total Time": 0.5, "Actual Rows": 1, "Actual Loops": 2}
      ]}, "Execution Time": 8.1}]"""
    val plan = ExplainPlan.postgres(json)
    assertEquals("Hash Join", plan.operation)
    assertEquals(listOf("Seq Scan", "Index Scan"), plan.children.map { it.operation })
    assertEquals("on orders o", plan.children[0].detail)
    assertEquals(1.0, plan.children[1].actualMillis)
    val table = ExplainPlan.table(plan, 9)
    assertEquals(listOf("Hash Join", "    Seq Scan", "    Index Scan"), table.rows.map { it[0] })
    // A missing value is an empty text, so the grid does not show it as a SQL null.
    assertTrue(table.rows.flatten().none { it == null })
    // The seq scan uses 6 of 8 ms.
    assertEquals(listOf("    Seq Scan"), table.rows.filter { it[6].orEmpty().contains("hot") }.map { it[0] })
    assertEquals(listOf("Seq Scan"), ExplainPlan.hotSpots(plan))
  }

  fun `test reads the MySQL and SQLite plans`() {
    val tree = """
      -> Nested loop inner join  (cost=1.10 rows=2) (actual time=0.05..0.10 rows=2 loops=1)
          -> Table scan on o  (cost=0.45 rows=2) (actual time=0.02..0.03 rows=2 loops=1)
          -> Single-row index lookup on c using PRIMARY (id=o.c)  (cost=0.30 rows=1) (actual time=0.01..0.02 rows=1 loops=2)
    """.trimIndent()
    val plan = ExplainPlan.mysqlTree(tree)!!
    assertEquals("Nested loop inner join", plan.operation)
    assertEquals(1.10, plan.cost)
    assertEquals(listOf("Table scan on o", "Single-row index lookup on c using PRIMARY (id=o.c)"), plan.children.map { it.operation })
    assertEquals(0.04, plan.children[1].actualMillis!!, 1e-9)
    val rows = ExplainPlan.mysqlRows(listOf(mapOf("select_type" to "SIMPLE", "table" to "t", "type" to "ALL", "key" to null, "rows" to "5", "Extra" to null)))
    assertEquals("SIMPLE t", rows.children.single().operation)
    val sqlite = ExplainPlan.sqlite(listOf(
      mapOf("id" to "2", "parent" to "0", "detail" to "SCAN o"),
      mapOf("id" to "5", "parent" to "0", "detail" to "SEARCH c USING INTEGER PRIMARY KEY (rowid=?)"),
      mapOf("id" to "7", "parent" to "5", "detail" to "LIST SUBQUERY 1"),
    ))
    assertEquals(listOf("SCAN o", "SEARCH c USING INTEGER PRIMARY KEY (rowid=?)"), sqlite.children.map { it.operation })
    assertEquals("LIST SUBQUERY 1", sqlite.children[1].children.single().operation)
  }

  fun `test offers the join clauses of the foreign keys`() {
    val model = CompletionModel(
      listOf(CompletionModel.TableInfo(null, "orders", listOf("id", "customer_id")), CompletionModel.TableInfo(null, "customers", listOf("id")),
             CompletionModel.TableInfo(null, "lines", listOf("order_id", "n"))),
      foreignKeys = listOf(
        CompletionModel.ForeignKey(null, "orders", listOf("customer_id"), null, "customers", listOf("id")),
        CompletionModel.ForeignKey(null, "lines", listOf("order_id"), null, "orders", listOf("id")),
      ),
    )
    val text = "SELECT * FROM orders o JOIN "
    val items = ConsoleCompletion.sql(model, text, text.length).items.filter { it.kind == ConsoleCompletion.Kind.JOIN }.map { it.text }
    assertEquals(listOf("customers c ON c.id = o.customer_id", "lines l ON l.order_id = o.id"), items)
    // Without a JOIN before the caret there is no join clause.
    val from = "SELECT * FROM "
    assertTrue(ConsoleCompletion.sql(model, from, from.length).items.none { it.kind == ConsoleCompletion.Kind.JOIN })
  }

  fun `test keeps and searches the query history`() {
    val old = QueryHistory.folder
    QueryHistory.folder = Files.createTempDirectory("history")
    try {
      QueryHistory.add("c1", QueryHistory.Entry("SELECT * FROM orders", 1, 5))
      QueryHistory.add("c1", QueryHistory.Entry("SELECT * FROM customers WHERE id = 1", 2, 6, error = "no"))
      QueryHistory.add("c1", QueryHistory.Entry("SELECT * FROM customers WHERE id = 1", 3, 7))
      QueryHistory.add("c2", QueryHistory.Entry("PING", 4, 1))
      assertEquals(listOf(3L, 1L), QueryHistory.entries("c1").map { it.time })
      assertEquals(listOf("SELECT * FROM customers WHERE id = 1"), QueryHistory.search("c1", "where CUSTOMERS").map { it.text })
      assertEquals(2, QueryHistory.search("c1", "").size)
      QueryHistory.clear("c1")
      assertTrue(QueryHistory.entries("c1").isEmpty())
      assertEquals(1, QueryHistory.entries("c2").size)
    }
    finally {
      QueryHistory.clear("c2")
      QueryHistory.folder = old
    }
  }
}
