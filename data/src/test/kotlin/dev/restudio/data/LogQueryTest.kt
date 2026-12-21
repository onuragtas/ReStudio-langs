package dev.restudio.data

import com.google.gson.JsonParser
import dev.restudio.data.graylog.GraylogLogs
import dev.restudio.data.logs.ElasticLogs
import dev.restudio.data.logs.Kql
import dev.restudio.data.logs.LogFields
import dev.restudio.data.logs.LogFilter
import dev.restudio.data.logs.LogHistograms
import dev.restudio.data.logs.LogQuery
import dev.restudio.data.logs.LogRecord
import dev.restudio.data.logs.LogStream
import dev.restudio.data.logs.QueryLanguage
import dev.restudio.data.logs.TimeRange
import junit.framework.TestCase
import java.time.Instant
import java.time.ZoneOffset

/** The query languages and the helpers of the log view, without a server. */
class LogQueryTest : TestCase() {
  private fun kql(text: String) = Kql.toDsl(text).toString()
  private fun json(text: String) = JsonParser.parseString(text).toString()

  fun `test KQL field values`() {
    assertEquals(json("""{"match":{"status":"500"}}"""), kql("status: 500"))
    assertEquals(json("""{"match_phrase":{"message":"order failed"}}"""), kql("""message: "order failed""""))
    assertEquals(json("""{"exists":{"field":"error.stack_trace"}}"""), kql("error.stack_trace: *"))
    assertEquals(json("""{"query_string":{"fields":["host.name"],"query":"api\\-*","analyze_wildcard":true}}"""), kql("host.name: api-*"))
    assertEquals(json("""{"range":{"http.duration_ms":{"gte":"500"}}}"""), kql("http.duration_ms >= 500"))
    assertEquals(json("""{"multi_match":{"type":"best_fields","query":"timeout","lenient":true}}"""), kql("timeout"))
    assertEquals(json("""{"multi_match":{"type":"phrase","query":"connection refused","lenient":true}}"""), kql("\"connection refused\""))
    assertEquals(json("""{"match_all":{}}"""), kql("  "))
  }

  fun `test KQL boolean logic`() {
    assertEquals(
      json("""{"bool":{"filter":[{"match":{"level":"error"}},{"bool":{"must_not":[{"match":{"service":"payments"}}]}}]}}"""),
      kql("level: error and not service: payments"))
    // "and" binds before "or", as in Kibana.
    assertEquals(
      json("""{"bool":{"should":[{"match":{"a":"1"}},{"bool":{"filter":[{"match":{"b":"2"}},{"match":{"c":"3"}}]}}],"minimum_should_match":1}}"""),
      kql("a:1 or b:2 and c:3"))
    assertEquals(
      json("""{"bool":{"should":[{"match":{"level":"error"}},{"match":{"level":"warn"}}],"minimum_should_match":1}}"""),
      kql("level: (error or warn)"))
    assertEquals(
      json("""{"bool":{"filter":[{"bool":{"should":[{"match":{"a":"1"}},{"match":{"b":"2"}}],"minimum_should_match":1}},{"match":{"c":"3"}}]}}"""),
      kql("(a:1 OR b:2) AND c:3"))
  }

  fun `test KQL escapes and nested fields`() {
    assertEquals(json("""{"match":{"path":"a:b"}}"""), kql("""path: a\:b"""))
    assertEquals(json("""{"match":{"note":"and"}}"""), kql("""note: \and"""))
    assertEquals(
      json("""{"nested":{"path":"items","query":{"bool":{"filter":[{"match":{"items.name":"pen"}},{"range":{"items.qty":{"gt":"2"}}}]}},"score_mode":"none"}}"""),
      kql("items: { name: pen and qty > 2 }"))
    val error = runCatching { Kql.toDsl("level: (error or") }.exceptionOrNull()
    assertTrue(error is Kql.KqlException)
    assertTrue(runCatching { Kql.toDsl("message: \"open") }.exceptionOrNull() is Kql.KqlException)
    assertEquals(listOf("level", "http.status"), Kql.fields("level: error and http.status >= 500 and timeout"))
  }

  fun `test Elasticsearch query of the view`() {
    val stream = LogStream("logs", "logs", LogStream.Kind.INDEX, "logs-*")
    val from = Instant.parse("2026-12-18T10:00:00Z")
    val to = Instant.parse("2026-12-18T11:00:00Z")
    val query = LogQuery(stream, "level: error", QueryLanguage.KQL, TimeRange.Absolute(from, to),
                         listOf(LogFilter("service", "orders"), LogFilter("host", "api-1", negate = true), LogFilter("trace.id", null),
                                LogFilter("pod", "x", enabled = false)))
    val dsl = ElasticLogs(NoTransport) { emptyList() }.query(query).toString()
    assertEquals(json("""{"bool":{"filter":[
      {"range":{"@timestamp":{"gte":"2026-12-18T10:00:00Z","lte":"2026-12-18T11:00:00Z","format":"strict_date_optional_time"}}},
      {"match":{"level":"error"}},{"match_phrase":{"service":"orders"}},{"exists":{"field":"trace.id"}}],
      "must_not":[{"match_phrase":{"host":"api-1"}}]}}"""), dsl)
    val lucene = ElasticLogs(NoTransport) { emptyList() }.query(query.copy(text = "status:[500 TO 599]", language = QueryLanguage.LUCENE, filters = emptyList()))
    assertTrue(lucene.toString().contains(""""query_string":{"query":"status:[500 TO 599]","analyze_wildcard":true}"""))
  }

  fun `test Graylog query of the view`() {
    val stream = LogStream("s1", "App", LogStream.Kind.STREAM)
    fun text(query: String, vararg filters: LogFilter) =
      GraylogLogs.queryText(LogQuery(stream, query, QueryLanguage.GRAYLOG, TimeRange.Relative(300), filters.toList()))
    assertEquals("*", text(""))
    assertEquals("level:3", text("level:3"))
    assertEquals("(level:3 OR level:4) AND source:\"api-1\" AND NOT service:\"pay \\\"x\\\"\" AND _exists_:trace_id",
                 text("level:3 OR level:4", LogFilter("source", "api-1"), LogFilter("service", "pay \"x\"", negate = true), LogFilter("trace_id", null)))
    assertEquals("kubernetes.pod:\"a\"", text("", LogFilter("kubernetes.pod", "a")))
    assertEquals("my\\ field:\"v\"", text("", LogFilter("my field", "v")))
  }

  fun `test Graylog field list with odd entries`() {
    val list = JsonParser.parseString("""[
      {"name":"message","type":{"type":"string","properties":["full-text-search"]}},
      {"name":"level","type":{"type":"long","properties":["enumerable","numeric"]}},
      {"name":"ctx_body","type":{"type":null,"properties":[null,"enumerable"]}},
      {"name":"ctx_headers","type":null},
      {"name":null,"type":{"type":"string"}},
      {"type":{"type":"string"}},
      "text"
    ]""")
    val fields = GraylogLogs.fieldsOf(list)
    assertEquals(listOf("message", "level", "ctx_body", "ctx_headers"), fields.map { it.name })
    assertEquals(listOf("string", "long", "string", "string"), fields.map { it.type })
    assertEquals(listOf(false, true, true, false), fields.map { it.aggregatable })
    assertEquals(emptyList<Any>(), GraylogLogs.fieldsOf(JsonParser.parseString("""{"error":"x"}""")))
  }

  fun `test fields of the records`() {
    fun record(vararg names: String) = LogRecord("", "", null, LinkedHashMap(names.associateWith { com.google.gson.JsonPrimitive("v") }))
    assertEquals(listOf("level", "message", "source", "timestamp"),
                 LogFields.recordFields(listOf(record("timestamp", "message"), record("source", "level", "message"))))
    assertEquals(emptyList<String>(), LogFields.recordFields(emptyList()))
  }

  fun `test index patterns and times`() {
    assertEquals("logs-app-*", ElasticLogs.patternOf("logs-app-2026.12.18"))
    assertEquals("filebeat-8.15.0-*", ElasticLogs.patternOf("filebeat-8.15.0-2026.12.18"))
    assertEquals("app-*", ElasticLogs.patternOf("app-000001"))
    assertEquals("orders", ElasticLogs.patternOf("orders"))
    assertEquals("graylog_0", ElasticLogs.patternOf("graylog_0"))
    val now = Instant.parse("2026-12-18T12:00:00Z")
    assertEquals(Instant.parse("2026-12-18T11:45:00Z"), TimeRange.parseTime("now-15m", now))
    assertEquals(Instant.parse("2026-12-16T12:00:00Z"), TimeRange.parseTime("now - 2d", now))
    assertEquals(Instant.parse("2026-12-18T09:30:00Z"), TimeRange.parseTime("2026-12-18 09:30", now, ZoneOffset.UTC))
    assertEquals(Instant.parse("2026-12-18T09:30:00Z"), TimeRange.parseTime("2026-12-18T12:30:00+03:00", now))
    assertNull(TimeRange.parseTime("yesterday-ish", now))
    assertEquals("15m", TimeRange.shortName(900))
    assertEquals("7d", TimeRange.shortName(7 * 86400))
    assertEquals(60_000L, LogHistograms.interval(now.minusSeconds(3600), now, 60))
    assertEquals("5m", LogHistograms.graylogUnit(300_000))
  }

  fun `test records and levels`() {
    val source = JsonParser.parseString("""{"a":{"b":1,"c":{"d":"x"}},"tags":["p","q"],"empty":{},"n":null}""").asJsonObject
    val fields = LogRecord.flatten(source)
    assertEquals(listOf("a.b", "a.c.d", "tags", "empty", "n"), fields.keys.toList())
    val record = LogRecord("1", "i", null, fields)
    assertEquals("p, q", record.text("tags"))
    assertNull(record.text("n"))
    assertEquals(LogFields.Level.ERROR, LogFields.level("3"))
    assertEquals(LogFields.Level.ERROR, LogFields.level("ERROR"))
    assertEquals(LogFields.Level.WARN, LogFields.level("warning"))
    assertEquals(LogFields.Level.INFO, LogFields.level("6"))
    assertNull(LogFields.level("hello"))
  }

  private object NoTransport : dev.restudio.data.elastic.ElasticTransport {
    override fun request(method: String, path: String, body: String?) = error("No server")
  }
}
