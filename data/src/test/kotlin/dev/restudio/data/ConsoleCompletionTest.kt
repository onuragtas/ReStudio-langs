package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.CompletionModel
import dev.restudio.data.api.CompletionModel.TableInfo
import dev.restudio.data.completion.ConsoleCompletion
import dev.restudio.data.completion.ConsoleCompletion.Kind

class ConsoleCompletionTest : BasePlatformTestCase() {
  private val model = CompletionModel(
    listOf(
      TableInfo("public", "orders", listOf("id", "customer_id", "total")),
      TableInfo("public", "customers", listOf("id", "name", "email")),
      TableInfo("sales", "invoices", listOf("id", "amount")),
      TableInfo("public", "big_orders", listOf("id", "total"), isView = true),
    ),
    listOf("SELECT", "FROM", "WHERE"),
  )

  /** The items at the `|` mark. */
  private fun at(text: String, extension: String = "sql", m: CompletionModel = model): ConsoleCompletion.Result {
    val offset = text.indexOf('|')
    return ConsoleCompletion.complete(extension, m, text.removeRange(offset, offset + 1), offset)
  }

  private fun ConsoleCompletion.Result.names(kind: Kind? = null) = items.filter { kind == null || it.kind == kind }.map { it.text }

  fun `test offers the tables after FROM and JOIN`() {
    val result = at("SELECT * FROM ord|")
    assertEquals("ord", result.prefix)
    assertEquals(listOf("orders", "customers", "invoices"), result.names(Kind.TABLE))
    assertEquals(listOf("big_orders"), result.names(Kind.VIEW))
    assertEquals(listOf("public", "sales"), result.names(Kind.SCHEMA))
    assertTrue(result.names(Kind.KEYWORD).isEmpty())
    assertTrue(at("SELECT * FROM orders o JOIN |").names(Kind.TABLE).isNotEmpty())
    assertTrue(at("SELECT * FROM orders, |").names(Kind.TABLE).isNotEmpty())
  }

  fun `test offers the columns of an alias`() {
    val result = at("SELECT o.| FROM orders o JOIN customers AS c ON c.id = o.customer_id")
    assertEquals("", result.prefix)
    assertEquals(listOf("id", "customer_id", "total"), result.names(Kind.COLUMN))
    assertEquals(listOf("id", "name", "email"), at("SELECT c.na| FROM orders o JOIN customers AS c ON true").names(Kind.COLUMN))
    assertEquals(listOf("id", "customer_id", "total"), at("SELECT orders.| FROM orders").names(Kind.COLUMN))
  }

  fun `test offers the tables of a schema`() {
    assertEquals(listOf("invoices"), at("SELECT * FROM sales.|").names(Kind.TABLE))
    assertEquals(listOf("id", "amount"), at("SELECT i.| FROM sales.invoices i").names(Kind.COLUMN))
  }

  fun `test offers the columns of the statement tables and the keywords elsewhere`() {
    val result = at("SELECT * FROM orders WHERE tot|")
    assertEquals("tot", result.prefix)
    assertEquals(listOf("id", "customer_id", "total"), result.names(Kind.COLUMN))
    assertTrue(result.names(Kind.KEYWORD).contains("WHERE"))
    // The other statement of the console does not add its tables.
    assertEquals(listOf("id", "name", "email"), at("SELECT * FROM orders;\nSELECT | FROM customers;").names(Kind.COLUMN))
  }

  fun `test offers redis commands only for the first word`() {
    val redis = CompletionModel(keywords = listOf("GET", "HGETALL"))
    assertEquals(listOf("GET", "HGETALL"), at("SET a 1\nHG|", "redis", redis).names())
    assertEquals("HG", at("SET a 1\nHG|", "redis", redis).prefix)
    assertTrue(at("GET us|", "redis", redis).items.isEmpty())
  }

  fun `test offers mongo collections, methods and fields`() {
    val mongo = CompletionModel(listOf(TableInfo(null, "orders", listOf("_id", "status"))), listOf("find", "aggregate"))
    assertEquals(listOf("orders", "runCommand", "getCollection"), at("db.or|", "js", mongo).names())
    assertEquals(listOf("find", "aggregate"), at("db.orders.f|", "js", mongo).names())
    val args = at("db.orders.find({st|", "js", mongo)
    assertEquals("st", args.prefix)
    assertEquals(listOf("_id", "status"), args.names(Kind.COLUMN))
    assertTrue(at("db.orders.find({status: {\$g|", "js", mongo).names(Kind.KEYWORD).contains("\$gt"))
  }
}
