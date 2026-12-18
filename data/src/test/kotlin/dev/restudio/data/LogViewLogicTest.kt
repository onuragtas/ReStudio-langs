package dev.restudio.data

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import dev.restudio.data.ai.mcp.McpLogTools
import dev.restudio.data.ai.mcp.McpToolError
import dev.restudio.data.logs.LogCursor
import dev.restudio.data.logs.LogFilter
import dev.restudio.data.logs.LogPatterns
import dev.restudio.data.logs.LogRecord
import dev.restudio.data.logs.QueryLanguage
import dev.restudio.data.logs.TimeRange
import dev.restudio.data.logs.ui.ColumnFormat
import dev.restudio.data.logs.ui.Density
import dev.restudio.data.logs.ui.LogCells
import dev.restudio.data.logs.ui.LogColumn
import dev.restudio.data.logs.ui.LogLayout
import dev.restudio.data.logs.ui.LogLinks
import dev.restudio.data.logs.ui.LogQueryField
import dev.restudio.data.logs.ui.LogViewSettings
import junit.framework.TestCase
import java.time.Duration
import java.time.Instant

/** The parts of the log view that do not need the IDE: the patterns, the code links, the highlight and the layout. */
class LogViewLogicTest : TestCase() {
  private fun record(message: String, id: String = message) = LogRecord(id, "logs", Instant.EPOCH, mapOf("message" to JsonPrimitive(message)))

  fun `test patterns group messages with other values`() {
    val records = listOf(
      record("order 1001 done in 35 ms", "a"), record("order 1002 done in 120 ms", "b"), record("order 77 done in 9 ms", "c"),
      record("user=u-17 login failed from 10.0.0.12", "d"), record("user=u-90 login failed from 10.0.0.7", "e"),
      record("Cache lookup key=product:12 hit=true", "f"),
    )
    val patterns = LogPatterns.group(records, "message")
    assertEquals("order <*> done in <*> ms", patterns[0].text)
    assertEquals(3, patterns[0].count)
    assertEquals("user=<*> login failed from <*>", patterns[1].text)
    assertEquals(2, patterns[1].count)
    assertEquals(3, patterns.size)
    assertEquals("message:\"order\" AND message:\"done\"", LogPatterns.query(patterns[0], "message"))
    // Only the first line counts: the stack trace does not make a new group.
    assertEquals(LogPatterns.of("Request failed: timeout"), LogPatterns.of("Request failed: timeout\n\tat a.B.c(B.java:10)"))
    assertEquals("trace <*> took <*>", LogPatterns.of("trace 4bf92f3577b34da6a3ce929d0e0e4736 took 2.5s"))
  }

  fun `test code links in the stack traces of many languages`() {
    fun first(line: String) = LogLinks.find(line).single().let { it.path to it.line }
    assertEquals("/app/shop/views.py" to 42, first("""  File "/app/shop/views.py", line 42, in create"""))
    assertEquals("/var/www/src/Order.php" to 17, first("PHP Fatal error: Uncaught Error in /var/www/src/Order.php on line 17"))
    assertEquals("/var/www/src/Order.php" to 88, first("#0 /var/www/src/Order.php(88): Shop\\Order->place()"))
    assertEquals("/src/Shop/OrderService.cs" to 31, first("   at Shop.OrderService.Place() in /src/Shop/OrderService.cs:line 31"))
    assertEquals("/go/src/shop/order.go" to 55, first("\t/go/src/shop/order.go:55 +0x1d"))
    assertEquals("/app/dist/order.js" to 12, first("    at place (file:///app/dist/order.js:12:7)"))
    assertEquals("src/main.rs" to 9, first("thread 'main' panicked at src/main.rs:9:5:"))
    // The exception filter of the IDE links a JVM frame, so this filter does not.
    assertTrue(LogLinks.find("\tat com.example.Order.place(Order.java:40)").isEmpty())
    assertTrue(LogLinks.find("version 1.2.3 is ready at 10:42").isEmpty())
  }

  fun `test highlight terms and ranges`() {
    assertEquals(listOf("payment failed", "timeout"), LogCells.highlightTerms("message:\"payment failed\" and timeout"))
    assertEquals(listOf("checkout"), LogCells.highlightTerms("service:checkout AND level:*"))
    assertEquals(listOf(0..2, 10..12), LogCells.ranges("Foo bar - foo", listOf("foo")))
    assertEquals(listOf(0..6), LogCells.ranges("abcdefg", listOf("abcd", "cdefg")))
  }

  fun `test cell texts`() {
    val time = Instant.parse("2026-12-18T09:30:00Z")
    val record = LogRecord("1", "logs", time, mapOf("message" to JsonPrimitive("hello"), "http.status" to JsonPrimitive(500),
                                                    "tags" to com.google.gson.JsonParser.parseString("[\"a\",\"b\"]")))
    assertEquals("2026-12-18T09:30:00.000Z", LogCells.text(record, "@timestamp", ColumnFormat.TIME_UTC, "@timestamp"))
    assertEquals("5 min ago", LogCells.text(record, "@timestamp", ColumnFormat.TIME_RELATIVE, "@timestamp", time.plusSeconds(300)))
    assertEquals("500", LogCells.text(record, "http.status", ColumnFormat.AUTO, "@timestamp"))
    assertEquals("[\"a\",\"b\"]", LogCells.text(record, "tags", ColumnFormat.AUTO, "@timestamp"))
    assertNull(LogCells.text(record, "missing", ColumnFormat.AUTO, "@timestamp"))
    assertTrue(LogCells.text(record, LogCells.SOURCE, ColumnFormat.AUTO, "@timestamp")!!.startsWith("message: hello"))
    assertEquals("3 h ago", LogCells.relative(Duration.ofHours(3)))
  }

  fun `test the word before the caret of the query field`() {
    assertEquals("service:pay", LogQueryField.token("level:error and service:pay", 27))
    assertEquals("(serv", LogQueryField.token("level:error and (serv", 21).let { "(" + it })
    assertEquals("message:\"payment fa", LogQueryField.token("message:\"payment fa", 19))
  }

  fun `test an old layout gets the new defaults`() {
    val layout = LogViewSettings.decodeLayout("""{"columns":[{"field":"@timestamp","width":180},{"field":"message"}],"wrap":true}""")!!
    assertEquals(listOf(LogColumn("@timestamp", 180), LogColumn("message")), layout.columns)
    assertTrue(layout.wrap)
    assertEquals(Density.COMPACT, layout.density)
    assertEquals(LogLayout().maxCellText, layout.maxCellText)
    val round = LogViewSettings.decodeLayout(com.google.gson.Gson().toJson(LogLayout(filters = listOf(LogFilter("service", "a", negate = true)))))!!
    assertEquals(listOf(LogFilter("service", "a", negate = true)), round.filters)
  }

  fun `test the MCP range and cursor`() {
    val now = Instant.parse("2026-12-18T12:00:00Z")
    assertEquals(TimeRange.Relative(7200), McpLogTools.range(JsonObject().apply { addProperty("last", "2h") }, now))
    val absolute = McpLogTools.range(JsonObject().apply { addProperty("from", "now-30m") }, now) as TimeRange.Absolute
    assertEquals(now.minusSeconds(1800) to now, absolute.from to absolute.to)
    assertTrue(runCatching { McpLogTools.range(JsonObject(), now) }.exceptionOrNull() is McpToolError)
    assertTrue(runCatching { McpLogTools.range(JsonObject().apply { addProperty("last", "soon") }, now) }.exceptionOrNull() is McpToolError)
    val cursor = LogCursor(listOf(JsonPrimitive(1734512400000L), JsonPrimitive(42)), 25)
    assertEquals(cursor, McpLogTools.decodeCursor(McpLogTools.encodeCursor(cursor)))
    assertTrue(runCatching { McpLogTools.decodeCursor("nope") }.exceptionOrNull() is McpToolError)
  }

  fun `test add to search`() {
    assertEquals("service.name:\"checkout\"", LogQueryField.withTerm("", "service.name", "checkout", false, QueryLanguage.KQL))
    assertEquals("log.level:error and not host.name:\"node-1\"", LogQueryField.withTerm("log.level:error", "host.name", "node-1", true, QueryLanguage.KQL))
    assertEquals("(a:1 or b:2) and c:\"x\"", LogQueryField.withTerm("a:1 or b:2", "c", "x", false, QueryLanguage.KQL))
    assertEquals("level:3 AND message:\"say \\\"hi\\\" C:\\\\tmp\"", LogQueryField.withTerm("level:3", "message", "say \"hi\" C:\\tmp", false, QueryLanguage.GRAYLOG))
    assertEquals("NOT source:\"a\"", LogQueryField.withTerm("*", "source", "a", true, QueryLanguage.LUCENE))
  }
}
