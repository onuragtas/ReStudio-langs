package dev.restudio.data

import com.google.gson.JsonParser
import dev.restudio.data.ai.mcp.McpGrafanaTools
import dev.restudio.data.ai.mcp.McpToolError
import dev.restudio.data.grafana.DashboardVariable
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

  private val dashboardJson = """{"uid":"pos","title":"POS Overview","time":{"from":"now-6h","to":"now"},
    "templating":{"list":[
     {"name":"job","label":"Job","type":"query","datasource":{"type":"prometheus","uid":"prom"},"query":{"query":"label_values(up, job)","refId":"A"},"current":{"text":"api","value":"api"},"includeAll":true,"allValue":".+"},
     {"name":"bank","type":"custom","query":"alpha,beta , gamma","current":{"value":["alpha","beta"]},"multi":true,"regex":"/^(a.*|b.*)$/"},
     {"name":"env","type":"constant","query":"prod","hide":2}]},
    "panels":[
     {"id":1,"type":"row","title":"Health","gridPos":{"x":0,"y":0,"w":24,"h":1}},
     {"id":3,"type":"timeseries","title":"Scrape time","gridPos":{"x":6,"y":1,"w":18,"h":8},"datasource":{"type":"prometheus","uid":"prom"},
      "targets":[{"refId":"A","expr":"rate(x{job=~\"${'$'}job\"}[${'$'}__rate_interval])","legendFormat":"{{instance}}"},{"refId":"B","expr":"y","hide":true}],"fieldConfig":{"defaults":{"unit":"s"}}},
     {"id":2,"type":"stat","title":"Up","gridPos":{"x":0,"y":1,"w":6,"h":4},"datasource":"prom","targets":[{"refId":"A","expr":"sum(up)"}],"options":{"reduceOptions":{"calcs":["mean"]}}},
     {"id":5,"type":"text","title":"Notes","gridPos":{"x":0,"y":9,"w":12,"h":4},"options":{"content":"# Runbook"}},
     {"id":6,"type":"row","title":"More","collapsed":true,"gridPos":{"x":0,"y":13,"w":24,"h":1},"panels":[
       {"id":7,"type":"gauge","title":"Heap","gridPos":{"x":0,"y":14,"w":8,"h":6},"targets":[{"refId":"A","expr":"heap","format":"table"}],"fieldConfig":{"defaults":{"unit":"bytes"}}}]}]}"""

  fun `test the model of a dashboard`() {
    val dashboard = dev.restudio.data.grafana.GrafanaDashboards.parse(JsonParser.parseString(dashboardJson).asJsonObject, "Payments")
    assertEquals("POS Overview", dashboard.title)
    assertEquals("now-6h", dashboard.defaultRange)
    assertEquals(listOf("Health", "Up", "Scrape time", "Notes", "More", "Heap"), dashboard.panels.map { it.title })
    assertEquals(listOf(null, "Health", "Health", "Health", null, "More"), dashboard.panels.map { it.row })
    val scrape = dashboard.panels.single { it.id == 3 }
    assertEquals("prom", scrape.datasourceUid)
    assertEquals(listOf(false, true), scrape.targets.map { it.hidden })
    assertEquals("{{instance}}", scrape.targets[0].legend)
    assertEquals("s", scrape.unit)
    assertEquals("mean", dashboard.panels.single { it.id == 2 }.reducer)
    assertEquals("prom", dashboard.panels.single { it.id == 2 }.datasourceUid)
    assertEquals("# Runbook", dashboard.panels.single { it.id == 5 }.text)
    assertTrue(dashboard.panels.single { it.id == 7 }.targets.single().instant)
    val (job, bank, env) = dashboard.variables
    assertEquals("label_values(up, job)", job.query)
    assertEquals(listOf("api"), job.current)
    assertEquals(".+", job.allValue)
    assertEquals(listOf("alpha", "beta", "gamma"), bank.options)
    assertEquals(listOf("alpha", "beta"), bank.current)
    assertTrue(bank.multi)
    assertTrue(env.hidden)
    assertEquals(listOf("prod"), env.current)
    assertEquals(listOf("alpha", "beta"), dev.restudio.data.grafana.GrafanaDashboards.filter(bank.options, bank.regex))
    assertEquals(listOf("api"), dev.restudio.data.grafana.GrafanaDashboards.filter(listOf("api-prod", "web"), "/(.*)-prod/"))
  }

  fun `test the variables in a query`() {
    val dashboard = dev.restudio.data.grafana.GrafanaDashboards.parse(JsonParser.parseString(dashboardJson).asJsonObject, null)
    val from = Instant.parse("2026-12-22T00:00:00Z")
    val to = from.plusSeconds(3600)
    fun fill(text: String, values: Map<String, List<String>>) = dev.restudio.data.grafana.GrafanaDashboards.interpolate(text, dashboard, values, from, to, Duration.ofSeconds(15))
    val values = mapOf("job" to listOf("api"), "bank" to listOf("alpha", "b.x"), "env" to listOf("prod"))
    assertEquals("x{job=~\"api\", bank=~\"(alpha|b\\.x)\"}", fill("x{job=~\"${'$'}job\", bank=~\"${'$'}{bank}\"}", values))
    assertEquals("rate(x[60s]) [15s] 3600s prod", fill("rate(x[${'$'}__rate_interval]) [${'$'}__interval] ${'$'}__range [[env]]", values))
    assertEquals("alpha,b.x alpha|b.x 'alpha','b.x'", fill("${'$'}{bank:csv} ${'$'}{bank:pipe} ${'$'}{bank:singlequote}", values))
    assertEquals(".+", fill("${'$'}job", mapOf("job" to listOf(DashboardVariable.ALL, "a", "b"))))
    assertEquals("(a|b)", fill("${'$'}bank", mapOf("bank" to listOf(DashboardVariable.ALL, "a", "b"))))
    assertEquals("${'$'}unknown", fill("${'$'}unknown", values))
    assertEquals("${from.toEpochMilli()}", fill("${'$'}__from", values))
  }

  fun `test the legends, the reducers and the units of the panels`() {
    val series = MetricSeries(mapOf("__name__" to "x", "instance" to "a:1"), listOf(MetricPoint(Instant.EPOCH, 1.0), MetricPoint(Instant.EPOCH.plusSeconds(1), 3.0)))
    assertEquals("a:1 (x)", dev.restudio.data.grafana.GrafanaDashboards.legend("{{instance}} ({{__name__}})", series))
    assertEquals("x{instance=\"a:1\"}", dev.restudio.data.grafana.GrafanaDashboards.legend("__auto", series))
    assertEquals(3.0, dev.restudio.data.grafana.GrafanaDashboards.reduce(series, "lastNotNull"))
    assertEquals(2.0, dev.restudio.data.grafana.GrafanaDashboards.reduce(series, "mean"))
    assertEquals(4.0, dev.restudio.data.grafana.GrafanaDashboards.reduce(series, "sum"))
    assertNull(dev.restudio.data.grafana.GrafanaDashboards.reduce(MetricSeries(emptyMap(), emptyList()), "mean"))
    fun unit(value: Double, unit: String?) = dev.restudio.data.grafana.GrafanaDashboards.formatUnit(value, unit)
    assertEquals("420 ms", unit(0.42, "s"))
    assertEquals("2.5 min", unit(150.0, "s"))
    assertEquals("1.5 s", unit(1500.0, "ms"))
    assertEquals("1.5 GiB", unit(1.5 * 1024 * 1024 * 1024, "bytes"))
    assertEquals("97.5%", unit(0.975, "percentunit"))
    assertEquals("12 req/s", unit(12.0, "reqps"))
    assertEquals("42", unit(42.0, null))
    assertEquals(Duration.ofMinutes(5), dev.restudio.data.grafana.GrafanaDashboards.parseDuration(">5m"))
  }

  fun `test the alert rules, the history and the annotations`() {
    val rules = dev.restudio.data.grafana.GrafanaAlerts.parseRules(JsonParser.parseString("""{"status":"success","data":{"groups":[
      {"name":"payments","file":"Payments","interval":10,"rules":[
        {"name":"Targets up","state":"firing","health":"ok","type":"alerting","lastEvaluation":"2026-12-22T09:47:00Z","labels":{"team":"payments"},
         "annotations":{"summary":"A target is up"},"query":"up","alerts":[{"state":"Alerting","activeAt":"2026-12-22T09:46:30Z","value":"1e+00",
         "labels":{"__name__":"up","__alert_rule_uid__":"x","job":"prometheus"}}]},
        {"name":"rate","type":"recording","query":"sum(x)"},
        {"name":"Quiet","state":"inactive","health":"nodata","type":"alerting","lastEvaluation":"0001-01-01T00:00:00Z","query":"y","lastError":"no data"}]}]}}"""), "Grafana")
    assertEquals(listOf("Targets up", "Quiet"), rules.map { it.name })
    val firing = rules[0]
    assertEquals("firing", firing.state)
    assertEquals("Payments", firing.folder)
    assertEquals("A target is up", firing.annotations["summary"])
    assertEquals(mapOf("__name__" to "up", "job" to "prometheus"), firing.instances.single().labels)
    assertEquals("firing", firing.instances.single().state)
    assertEquals(Instant.parse("2026-12-22T09:46:30Z"), firing.instances.single().activeAt)
    assertEquals("normal", rules[1].state)
    assertNull(rules[1].lastEvaluation)
    assertEquals("no data", rules[1].error)
    val marks = dev.restudio.data.grafana.GrafanaAlerts.parseAnnotations(JsonParser.parseString("""[
      {"time":1797932186000,"timeEnd":1797932186000,"text":"Deploy 1.4.2","tags":["deploy"],"dashboardUID":"pos","panelId":null},
      {"time":1797932790000,"timeEnd":1797932850000,"text":"Window","tags":[],"dashboardUID":"","alertName":"Targets up"}]"""))
    assertEquals(listOf("Window", "Deploy 1.4.2"), marks.map { it.text })
    assertEquals("pos", marks[1].dashboardUid)
    assertNull(marks[0].dashboardUid)
    assertNull(marks[1].end)
    assertEquals(Instant.ofEpochMilli(1797932850000), marks[0].end)
  }

  fun `test the errors and the values of the alert history`() {
    val events = dev.restudio.data.grafana.GrafanaAlerts.parseHistory(JsonParser.parseString("""[
      {"time":1797938960000,"alertName":"Bad query","newState":"Error","prevState":"Normal","text":"Bad query {ref_id=A} - Error",
       "data":{"error":"[sse.dataQueryError] failed to execute query [A]: bad_data: parse error"}},
      {"time":1797938970000,"alertName":"Targets up","newState":"Alerting","prevState":"Normal","text":"Targets up - A=1","data":{"values":{"A":1,"C":1}}}]"""))
    assertEquals("Error", events[0].state)
    assertEquals("[sse.dataQueryError] failed to execute query [A]: bad_data: parse error", events[0].error)
    assertEquals(mapOf("A" to 1.0, "C" to 1.0), events[1].values)
    assertNull(events[1].error)
    // The frame of /api/v1/rules/history, with the time in microseconds.
    val frame = dev.restudio.data.grafana.GrafanaAlerts.parseHistoryFrame(JsonParser.parseString("""{"schema":{"fields":[
      {"name":"time"},{"name":"text"},{"name":"prev"},{"name":"next"},{"name":"data"}]},
      "data":{"values":[[1797938960000000],["Bad query {alertname=Bad query} - Error"],["Normal"],["Error"],["{\"error\":\"parse error\",\"values\":{\"B\":2}}"]]}}"""), null)
    val event = frame.single()
    assertEquals(Instant.ofEpochMilli(1797938960000), event.time)
    assertEquals("Bad query", event.rule)
    assertEquals("Normal" to "Error", event.previous to event.state)
    assertEquals("parse error", event.error)
    assertEquals(mapOf("B" to 2.0), event.values)
    assertEquals(emptyList<Any>(), dev.restudio.data.grafana.GrafanaAlerts.parseHistoryFrame(JsonParser.parseString("""{"message":"ruleUID is required"}"""), null))
    val rules = dev.restudio.data.grafana.GrafanaAlerts.parseRules(JsonParser.parseString("""{"data":{"groups":[{"name":"g","file":"F","rules":[
      {"name":"Bad query","state":"inactive","health":"error","type":"alerting","lastError":"parse error","query":"sum(",
       "alerts":[{"state":"Error","activeAt":"2026-12-22T11:29:20Z","value":"","labels":{"ref_id":"A"},"annotations":{"Error":"parse error","summary":"Broken"}}]}]}]}}"""), "Grafana")
    val instance = rules.single().instances.single()
    assertEquals("error", instance.state)
    assertEquals("parse error", instance.error)
    assertNull(instance.value)
    assertEquals("error", rules.single().health)
  }

  fun `test the Grafana kind`() {
    assertTrue(DataKind.GRAFANA.hasLogs)
    assertFalse(DataKind.GRAFANA.hasConsole)
    assertEquals(3000, DataKind.GRAFANA.defaultPort)
    assertEquals(7, McpGrafanaTools.ALL.size)
  }
}
