package dev.restudio.data

import com.google.gson.JsonParser
import dev.restudio.data.ai.mcp.McpGrafanaTools
import dev.restudio.data.ai.mcp.McpToolError
import dev.restudio.data.grafana.GrafanaApi
import dev.restudio.data.grafana.GrafanaDatasource
import dev.restudio.data.grafana.GrafanaLoki
import dev.restudio.data.grafana.MetricPoint
import dev.restudio.data.grafana.MetricSeries
import dev.restudio.data.grafana.ui.MetricChart
import dev.restudio.data.logs.LogFilter
import dev.restudio.data.logs.LogQuery
import dev.restudio.data.logs.LogStream
import dev.restudio.data.logs.QueryLanguage
import dev.restudio.data.logs.TimeRange
import dev.restudio.data.logs.ui.LogQueryField
import dev.restudio.data.model.DataKind
import junit.framework.TestCase
import java.time.Duration
import java.time.Instant

class GrafanaTest : TestCase() {
  fun `test a matrix, a vector and a scalar`() {
    val matrix = GrafanaApi.parse(JsonParser.parseString("""{"status":"success","data":{"resultType":"matrix","result":[
      {"metric":{"__name__":"up","job":"api"},"values":[[1700000000,"1"],[1700000060,"0"],[1700000120,"NaN"]]}]}}"""))
    assertEquals("matrix", matrix.type)
    val series = matrix.series.single()
    assertEquals("up{job=\"api\"}", series.title)
    assertEquals(3, series.points.size)
    assertEquals(Instant.ofEpochSecond(1700000060), series.points[1].time)
    assertTrue(series.points[2].value.isNaN())
    assertEquals(0.0, series.min)
    assertEquals(1.0, series.max)
    assertEquals(0.5, series.average)

    val vector = GrafanaApi.parse(JsonParser.parseString("""{"status":"success","data":{"resultType":"vector","result":[
      {"metric":{"le":"0.5"},"value":[1700000000.5,"+Inf"]}]},"warnings":["slow"]}"""))
    assertEquals(Double.POSITIVE_INFINITY, vector.series.single().last)
    assertEquals("{le=\"0.5\"}", vector.series.single().title)
    assertEquals(listOf("slow"), vector.warnings)
    assertEquals(42.0, GrafanaApi.parse(JsonParser.parseString("""{"status":"success","data":{"resultType":"scalar","result":[1700000000,"42"]}}""")).series.single().last)
    assertEquals("bad", runCatching { GrafanaApi.parse(JsonParser.parseString("""{"status":"error","error":"bad"}""")) }.exceptionOrNull()?.message)
  }

  fun `test the legend of the series`() {
    fun series(vararg labels: Pair<String, String>) = MetricSeries(labels.toMap(), emptyList())
    assertEquals(listOf("bank=\"alpha\"", "bank=\"beta\""),
                 MetricSeries.legends(listOf(series("__name__" to "pos", "bank" to "alpha", "env" to "prod"), series("__name__" to "pos", "bank" to "beta", "env" to "prod"))))
    assertEquals(listOf("up{job=\"api\"}"), MetricSeries.legends(listOf(series("__name__" to "up", "job" to "api"))))
    assertEquals(listOf("a, x=\"1\"", "b, x=\"2\""), MetricSeries.legends(listOf(series("__name__" to "a", "x" to "1"), series("__name__" to "b", "x" to "2"))))
    assertEquals(listOf("{}", "{}"), MetricSeries.legends(listOf(series(), series())))
  }

  fun `test the gaps of a series`() {
    val start = Instant.parse("2026-12-22T02:00:00Z")
    fun at(minute: Long) = MetricPoint(start.plusSeconds(minute * 60), 1.0)
    val series = MetricSeries(emptyMap(), listOf(at(0), at(1), at(2), at(15), at(16)))
    val gaps = series.gaps(start, start.plusSeconds(30 * 60), Duration.ofMinutes(1))
    assertEquals(listOf(start.plusSeconds(120) to start.plusSeconds(900), start.plusSeconds(960) to start.plusSeconds(1800)), gaps)
    assertEquals(listOf(start to start.plusSeconds(60)), MetricSeries(emptyMap(), emptyList()).gaps(start, start.plusSeconds(60), Duration.ofSeconds(15)))
  }

  fun `test the data sources of the front end settings`() {
    val settings = JsonParser.parseString("""{"datasources":{
      "Prometheus":{"uid":"p1","type":"prometheus","name":"Prometheus","isDefault":true},
      "Logs":{"uid":"l1","type":"loki","name":"Logs"},
      "-- Grafana --":{"uid":"grafana","type":"grafana","name":"-- Grafana --"},
      "VM":{"uid":"v1","type":"victoriametrics-metrics-datasource","name":"VM"},
      "PG":{"uid":"g1","type":"grafana-postgresql-datasource","name":"PG"}}}""")
    val sources = GrafanaApi.fromSettings(settings).associateBy { it.uid }
    assertEquals(setOf("p1", "l1", "v1", "g1"), sources.keys)
    assertTrue(sources.getValue("p1").isDefault)
    assertEquals(GrafanaDatasource.Family.METRICS, sources.getValue("v1").family)
    assertEquals(GrafanaDatasource.Family.LOGS, sources.getValue("l1").family)
    assertEquals(GrafanaDatasource.Family.OTHER, sources.getValue("g1").family)
  }

  fun `test the automatic step`() {
    val now = Instant.parse("2026-12-22T02:00:00Z")
    assertEquals(Duration.ofSeconds(15), GrafanaApi.autoStep(now.minusSeconds(3600), now))
    assertEquals(Duration.ofMinutes(5), GrafanaApi.autoStep(now.minus(Duration.ofDays(1)), now))
    assertEquals(Duration.ofSeconds(1), GrafanaApi.autoStep(now.minusSeconds(60), now))
  }

  fun `test the LogQL of the log view`() {
    val stream = LogStream("l1", "Logs", LogStream.Kind.STREAM)
    fun logql(text: String, vararg filters: LogFilter) =
      GrafanaLoki.expression(LogQuery(stream, text, QueryLanguage.LOGQL, TimeRange.Relative(300), filters.toList()), listOf("app", "level"))
    assertEquals("{app=~\".+\"}", logql(""))
    assertEquals("{app=~\".+\"} |= \"timeout \\\"pos\\\"\"", logql("timeout \"pos\""))
    assertEquals("{app=\"pay\"} |= \"x\"", logql("{app=\"pay\"} |= \"x\""))
    assertEquals("{app=~\".+\"} | json | status=\"500\"", logql("| json | status=\"500\""))
    assertEquals("{app=~\".+\"} | level=\"error\" | app!=\"web\"", logql("", LogFilter("level", "error"), LogFilter("app", "web", negate = true)))
    assertEquals("{app=~\".+\"} | json | trace_id!=\"\"", logql("", LogFilter("trace_id", null)))
    assertEquals("{app=~\".+\"} != \"health\"", logql("", LogFilter("line", "health", negate = true)))
    assertEquals("{app=~\".+\"}", logql("", LogFilter("level", "error", enabled = false)))
    assertEquals("{job=~\".+\"}", GrafanaLoki.expression(LogQuery(stream, "", QueryLanguage.LOGQL, TimeRange.Relative(300)), emptyList()))
    assertEquals("| level=\"error\"", LogQueryField.withTerm("", "level", "error", false, QueryLanguage.LOGQL))
    assertEquals("{app=\"x\"} | level!=\"debug\"", LogQueryField.withTerm("{app=\"x\"}", "level", "debug", true, QueryLanguage.LOGQL))
  }

  fun `test the records of Loki`() {
    val answer = JsonParser.parseString("""{"status":"success","data":{"resultType":"streams","result":[
      {"stream":{"app":"pay","level":"error"},"values":[["1766368800000000001","{\"message\":\"timeout\",\"bank\":{\"name\":\"alpha\"}}"]]},
      {"stream":{"app":"web"},"values":[["1766368800000000000","plain line"]]}]}}""")
    val records = GrafanaLoki.records(answer).sortedBy { it.sort[0].asLong }
    assertEquals(listOf("plain line", "{\"message\":\"timeout\",\"bank\":{\"name\":\"alpha\"}}"), records.map { it.text("line") })
    assertEquals("timeout", records[1].text("message"))
    assertEquals("alpha", records[1].text("bank.name"))
    assertEquals("error", records[1].text("level"))
    assertEquals(Instant.ofEpochSecond(1766368800, 1), records[1].time)
    assertEquals(1766368800000000001, GrafanaLoki.nanos(records[1].time!!))
  }

  fun `test the time range and the durations of the tools`() {
    val now = Instant.parse("2026-12-22T03:00:00Z")
    fun range(json: String) = McpGrafanaTools.range(JsonParser.parseString(json).asJsonObject, now)
    assertEquals(now.minusSeconds(3600) to now, range("{}"))
    assertEquals(now.minus(Duration.ofDays(7)) to now, range("""{"last":"7d"}"""))
    assertEquals(Instant.parse("2026-12-22T01:00:00Z") to Instant.parse("2026-12-22T02:00:00Z"),
                 range("""{"from":"2026-12-22T01:00:00Z","to":"2026-12-22T02:00:00Z"}"""))
    assertEquals(now.minusSeconds(6 * 3600) to now, range("""{"from":"now-6h"}"""))
    assertTrue(runCatching { range("""{"last":"soon"}""") }.exceptionOrNull() is McpToolError)
    assertTrue(runCatching { range("""{"from":"2026-12-22T04:00:00Z"}""") }.exceptionOrNull() is McpToolError)
    assertEquals(Duration.ofSeconds(30), McpGrafanaTools.duration("30s"))
    assertEquals(Duration.ofDays(14), McpGrafanaTools.duration("2w"))
    assertNull(McpGrafanaTools.duration("0m"))
    assertNull(McpGrafanaTools.duration("5"))
  }

  fun `test the axis of the chart`() {
    assertEquals(listOf(0.0, 0.2, 0.4, 0.6, 0.8, 1.0), MetricChart.ticks(0.0, 1.0))
    assertEquals(listOf(0.0, 500.0, 1000.0, 1500.0), MetricChart.ticks(0.0, 1430.0, 3))
    assertEquals("15k", MetricChart.format(15_000.0))
    assertEquals("2.5M", MetricChart.format(2_500_000.0))
    assertEquals("0.123", MetricChart.format(0.123))
    assertEquals("0", MetricChart.format(0.0))
    assertEquals("42", MetricChart.format(42.0))
  }

  fun `test the Grafana kind`() {
    assertTrue(DataKind.GRAFANA.hasLogs)
    assertFalse(DataKind.GRAFANA.hasConsole)
    assertEquals(3000, DataKind.GRAFANA.defaultPort)
    assertEquals(setOf("grafana_datasources", "grafana_metrics", "grafana_query"), McpGrafanaTools.ALL)
  }
}
