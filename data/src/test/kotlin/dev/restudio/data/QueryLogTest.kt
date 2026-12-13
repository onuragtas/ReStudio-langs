package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.QueryResult
import dev.restudio.data.log.QueryLog
import dev.restudio.data.ui.ResultTableModel

class QueryLogTest : BasePlatformTestCase() {
  fun `test the run times read like DataGrip`() {
    assertEquals("475 ms", QueryLog.duration(475))
    assertEquals("1 s 796 ms", QueryLog.duration(1796))
    assertEquals("2 m 5 s", QueryLog.duration(125_000))
  }

  fun `test the log keeps the queries and the results of each source`() {
    val log = QueryLog.getInstance(project)
    log.clear()
    var changes = 0
    log.addListener(testRootDisposable) { changes++ }
    log.connected("c1", null)
    log.statement("c1", "orders", "SELECT * FROM orders\n", 1000, 35, QueryResult.Table(listOf("id"), listOf(listOf("1"), listOf("2")), false, 35), null)
    log.statement("c1", "console", "DELETE FROM x", 2000, 1200, null, "no such table: x")
    log.connected("c2", IllegalStateException("refused"))
    assertEquals(6, changes)
    val orders = log.entries("c1", "orders")
    assertEquals(listOf(QueryLog.Kind.QUERY, QueryLog.Kind.RESULT), orders.map { it.kind })
    assertEquals("SELECT * FROM orders", orders[0].text)
    assertEquals("2 rows retrieved starting from 1 in 35 ms", orders[1].text)
    assertEquals(1035L, orders[1].time)
    assertEquals("no such table: x", log.entries("c1", "console").last().text)
    assertEquals(listOf("orders" to 35L, "console" to 1200L), log.sources().getValue("c1").map { it.name to it.lastMillis })
    assertEquals(emptyList<QueryLog.Source>(), log.sources().getValue("c2"))
    assertTrue(log.entries("c2").single().text.contains("refused"))
    log.clear()
    assertTrue(log.entries().isEmpty())
  }

  fun `test the result table aligns the number columns to the right`() {
    val model = ResultTableModel()
    model.set(QueryResult.Table(listOf("id", "zip", "name", "price", "empty"),
                                listOf(listOf("1", "01234", "ada", "-2.5", null), listOf("20", "99999", "bob", "1E3", null)), false, 0))
    assertEquals(listOf(true, false, false, true, false), (0 until 5).map(model::isNumeric))
  }
}
