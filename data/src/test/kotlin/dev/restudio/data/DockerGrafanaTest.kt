package dev.restudio.data

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.DockerSupport.cleanup
import dev.restudio.data.DockerSupport.docker
import dev.restudio.data.DockerSupport.freePort
import dev.restudio.data.DockerSupport.retry
import dev.restudio.data.ai.mcp.McpGrafanaTools
import dev.restudio.data.ai.mcp.McpToolError
import dev.restudio.data.api.NodeKind
import dev.restudio.data.elastic.ElasticAdapter
import dev.restudio.data.elastic.ElasticClient
import dev.restudio.data.grafana.GrafanaSession
import dev.restudio.data.logs.LogFilter
import dev.restudio.data.logs.LogQuery
import dev.restudio.data.logs.QueryLanguage
import dev.restudio.data.logs.TimeRange
import dev.restudio.data.logs.ui.LogViewEditor
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnector
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.TlsMode
import dev.restudio.data.ui.SourceTab
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant

/**
 * Grafana with Prometheus, VictoriaMetrics and Loki in Docker. The IDE connects to Grafana with the token of a Viewer
 * service account and reads the other servers only through the data source proxy of Grafana.
 */
class DockerGrafanaTest : BasePlatformTestCase() {
  fun `test Grafana with Prometheus, VictoriaMetrics and Loki`() {
    if (!DockerSupport.enabled) return
    val network = "restudio-grafana-net"
    val names = listOf("restudio-grafana", "restudio-grafana-prom", "restudio-grafana-vm", "restudio-grafana-loki")
    val grafanaPort = freePort()
    val vmPort = freePort()
    val lokiPort = freePort()
    cleanup(names, listOf(network)) {
      docker("network", "create", network)
      docker("run", "-d", "--name", names[1], "--network", network, "prom/prometheus:v3.17.0",
             "--config.file=/etc/prometheus/prometheus.yml", "--web.enable-lifecycle")
      docker("run", "-d", "--name", names[2], "--network", network, "-p", "127.0.0.1:$vmPort:8428", "victoriametrics/victoria-metrics:v1.159.0")
      docker("run", "-d", "--name", names[3], "--network", network, "-p", "127.0.0.1:$lokiPort:3100", "grafana/loki:3.6.24")
      docker("run", "-d", "--name", names[0], "--network", network, "-p", "127.0.0.1:$grafanaPort:3000",
             "-e", "GF_SECURITY_ADMIN_PASSWORD=secret", "grafana/grafana:13.3.3")

      val admin = ElasticClient(listOf("http://localhost:$grafanaPort"), ElasticAdapter.authorization("admin", "secret"), TlsMode.DISABLE, "")
      retry(180) { check(admin.request("GET", "/api/health", null).asJsonObject.get("database").asString == "ok") }
      fun source(json: String) = retry(60) { admin.request("POST", "/api/datasources", json) }
      source("""{"name":"Prometheus","uid":"prom","type":"prometheus","url":"http://${names[1]}:9090","access":"proxy","isDefault":true}""")
      source("""{"name":"VictoriaMetrics","uid":"vm","type":"prometheus","url":"http://${names[2]}:8428","access":"proxy"}""")
      source("""{"name":"Loki","uid":"loki","type":"loki","url":"http://${names[3]}:3100","access":"proxy"}""")
      val account = admin.request("POST", "/api/serviceaccounts", """{"name":"restudio","role":"Viewer"}""").asJsonObject.get("id").asInt
      val token = admin.request("POST", "/api/serviceaccounts/$account/tokens", """{"name":"ide"}""").asJsonObject.get("key").asString
      // A folder with a dashboard, a rule that fires, and a deploy annotation.
      admin.request("POST", "/api/folders", """{"title":"Payments","uid":"payments"}""")
      admin.request("POST", "/api/dashboards/db", DASHBOARD)
      admin.request("POST", "/api/v1/provisioning/alert-rules", RULE)
      admin.request("POST", "/api/v1/provisioning/alert-rules", BAD_RULE)
      admin.request("PUT", "/api/v1/provisioning/folder/payments/rule-groups/payments", """{"interval":10,"rules":[]}""")
      admin.request("POST", "/api/annotations", """{"dashboardUID":"pos","time":${Instant.now().minusSeconds(600).toEpochMilli()},"tags":["deploy"],"text":"Deploy payment 1.4.2"}""")

      // The payment time of a POS: one point each minute for 30 minutes, without points from minute 10 to 25.
      val now = Instant.now()
      val start = now.minusSeconds(30 * 60)
      val lines = (0..30).filter { it !in 10..25 }.joinToString("\n") { minute ->
        "restudio_pos_duration_seconds{bank=\"alpha\"} ${0.2 + minute / 100.0} ${start.plusSeconds(minute * 60L).toEpochMilli()}"
      }
      retry(60) { post("http://localhost:$vmPort/api/v1/import/prometheus", lines, "text/plain") }
      // Three log lines of a payment service, two of them errors.
      val nanos = (now.toEpochMilli() - 60_000) * 1_000_000
      val push = """{"streams":[
        {"stream":{"app":"payment","level":"error"},"values":[["$nanos","{\"message\":\"pos timeout\",\"bank\":\"alpha\"}"],["${nanos + 1000}","{\"message\":\"pos refused\",\"bank\":\"alpha\"}"]]},
        {"stream":{"app":"payment","level":"info"},"values":[["${nanos + 2000}","{\"message\":\"paid\",\"bank\":\"alpha\"}"]]}]}"""
      retry(120) { post("http://localhost:$lokiPort/loki/api/v1/push", push, "application/json") }

      val config = ConnectionConfig().apply { id = "grafana-test"; name = "grafana"; kind = DataKind.GRAFANA; host = "localhost"; port = grafanaPort }
      (retry(60) { DataConnector.connect(config, token, null) } as GrafanaSession).use { session ->
        // The tree: a metric source is a plain node, a Loki source opens in the log view.
        val top = session.children(null)
        assertEquals(listOf("Data sources", "Dashboards", "Alerts"), top.map { it.name })
        val nodes = session.children(top[0]).associateBy { it.name }
        assertEquals(setOf("Prometheus", "VictoriaMetrics", "Loki"), nodes.keys)
        assertEquals(NodeKind.VIEW, nodes.getValue("Loki").kind)
        assertEquals("loki", nodes.getValue("Loki").path[LogViewEditor.STREAM])
        assertEquals(NodeKind.VIEW, nodes.getValue("Prometheus").kind)
        assertNull(nodes.getValue("Prometheus").path[LogViewEditor.STREAM])
        assertEquals("prometheus · default", nodes.getValue("Prometheus").detail)

        val api = session.api
        val prometheus = api.datasource("Prometheus")
        val up = retry(120) {
          api.rangeQuery(prometheus, "up", Instant.now().minusSeconds(300), Instant.now(), Duration.ofSeconds(15)).also { check(it.series.isNotEmpty()) }
        }
        assertEquals("prometheus", up.series.single().labels["job"])
        assertEquals(1.0, up.series.single().last)

        val vm = api.datasource("vm")
        // VictoriaMetrics makes imported points searchable after a short time.
        val pos = retry(60) { api.rangeQuery(vm, "restudio_pos_duration_seconds", start, now, Duration.ofSeconds(60)).series.single() }
        assertEquals("alpha", pos.labels["bank"])
        val gaps = pos.gaps(start, now, Duration.ofSeconds(60))
        assertTrue("gaps: $gaps", gaps.any { Duration.between(it.first, it.second) >= Duration.ofMinutes(10) })
        assertTrue(api.metricNames(vm, "pos").contains("restudio_pos_duration_seconds"))
        assertEquals(listOf("alpha"), api.labelValues(vm, "bank", "restudio_pos_duration_seconds"))
        assertTrue(runCatching { api.rangeQuery(vm, "sum(", start, now, Duration.ofSeconds(60)) }.exceptionOrNull()?.message.orEmpty().isNotEmpty())

        // The MCP tools.
        fun mcp(name: String, json: String): JsonObject = McpGrafanaTools.call(name, session, JsonParser.parseString(json).asJsonObject).asJsonObject
        val families = mcp("grafana_datasources", "{}").getAsJsonArray("datasources").associate {
          it.asJsonObject.get("name").asString to it.asJsonObject.get("family").asString
        }
        assertEquals(mapOf("Loki" to "logs", "Prometheus" to "metrics", "VictoriaMetrics" to "metrics"), families)
        val query = mcp("grafana_query", """{"datasource":"VictoriaMetrics","query":"restudio_pos_duration_seconds","last":"35m","step":"1m"}""")
        val series = query.getAsJsonArray("series").single().asJsonObject
        assertEquals("alpha", series.getAsJsonObject("labels").get("bank").asString)
        assertTrue(series.toString(), series.getAsJsonArray("gaps").any { it.asJsonObject.get("seconds").asLong >= 600 })
        assertTrue(series.get("max").asDouble > series.get("min").asDouble)
        val instant = mcp("grafana_query", """{"datasource":"prom","query":"count(up)","instant":true}""")
        assertEquals(1.0, instant.getAsJsonArray("series").single().asJsonObject.get("value").asDouble)
        assertTrue(mcp("grafana_metrics", """{"datasource":"vm","contains":"pos"}""").getAsJsonArray("values").any { it.asString == "restudio_pos_duration_seconds" })
        val errors = retry(60) {
          mcp("grafana_query", """{"datasource":"Loki","query":"sum by (level) (count_over_time({app=\"payment\"}[10m]))","instant":true}""")
            .getAsJsonArray("series").also { check(it.size() == 2) }
        }
        assertEquals(2.0, errors.single { it.asJsonObject.getAsJsonObject("labels").get("level").asString == "error" }.asJsonObject.get("value").asDouble)
        assertTrue(runCatching { mcp("grafana_query", """{"datasource":"Loki","query":"{app=\"payment\"}"}""") }.exceptionOrNull() is McpToolError)
        assertTrue(runCatching { mcp("grafana_query", """{"datasource":"nothing","query":"up"}""") }.exceptionOrNull() is McpToolError)

        // The log view of Loki.
        val logs = session.logs
        val stream = logs.streams().single()
        assertEquals("Loki", stream.title)
        assertTrue(logs.fields(stream).map { it.name }.containsAll(listOf("timestamp", "line", "app", "level")))
        val all = retry(60) {
          logs.search(LogQuery(stream, "", QueryLanguage.LOGQL, TimeRange.Relative(900))).also { check(it.records.size == 3) }
        }
        assertEquals(3L, all.total)
        assertEquals(listOf("paid", "pos refused", "pos timeout"), all.records.map { it.text("message") })
        val failed = logs.search(LogQuery(stream, "pos", QueryLanguage.LOGQL, TimeRange.Relative(900), listOf(LogFilter("level", "error"))))
        assertEquals(2, failed.records.size)
        val json = logs.search(LogQuery(stream, "", QueryLanguage.LOGQL, TimeRange.Relative(900), listOf(LogFilter("message", "paid"))))
        assertEquals(listOf("paid"), json.records.map { it.text("message") })
        val first = LogQuery(stream, "", QueryLanguage.LOGQL, TimeRange.Relative(900), size = 2)
        val page = logs.search(first)
        val next = logs.search(first.copy(after = page.next))
        assertEquals(listOf("pos timeout"), next.records.map { it.text("message") })
        val histogram = logs.histogram(LogQuery(stream, "", QueryLanguage.LOGQL, TimeRange.Relative(900)), 30, "level")
        assertEquals(3L, histogram.buckets.sumOf { it.count })
        assertEquals(mapOf("error" to 2L, "info" to 1L), logs.values(LogQuery(stream, "", QueryLanguage.LOGQL, TimeRange.Relative(900)), "level", 10).values.toMap())
        assertEquals(listOf("alpha"), logs.values(LogQuery(stream, "", QueryLanguage.LOGQL, TimeRange.Relative(900)), "bank", 10).values.map { it.first })

        // The editors: the metric view runs the query "up", and the log view shows the three records.
        // The dashboards: the folder tree, the variables and the panels.
        val payments = session.children(top[1]).single { it.name == "Payments" }
        val board = session.children(payments).single()
        assertEquals("POS Overview", board.name)
        assertEquals("payments", board.detail)
        val dashboards = session.dashboards
        assertEquals("pos", dashboards.find("POS").uid)
        val model = dashboards.load("pos")
        val job = model.variables.single { it.name == "job" }
        val now2 = Instant.now()
        assertEquals(listOf("prometheus"), dashboards.options(model, job, dashboards.defaults(model), now2.minusSeconds(3600), now2))
        val panels = dashboards.run(model, mapOf("job" to listOf(dev.restudio.data.grafana.DashboardVariable.ALL)), start, Instant.now()).associateBy { it.panel.title }
        assertEquals(listOf("Targets up", "POS time", "Targets", "Notes", "Payment logs", "Heap"), panels.keys.toList())
        assertEquals(1.0, dev.restudio.data.grafana.GrafanaDashboards.reduce(panels.getValue("Targets up").series.single(), "lastNotNull"))
        assertEquals(listOf("alpha"), panels.getValue("POS time").legends)
        assertTrue(panels.getValue("POS time").queries.single().second.contains("bank=~\"alpha\""))
        assertEquals(listOf("prometheus"), panels.getValue("Targets").series.map { it.labels["job"] })
        assertEquals(3, panels.getValue("Payment logs").lines.size)
        assertTrue(panels.getValue("Heap").series.single().last!! > 0)
        assertNull(panels.values.firstNotNullOfOrNull { it.error })

        // The alerts and the annotations.
        val alerts = session.alerts
        val rule = retry(120) { alerts.rules().single { it.name == "Targets up" }.also { check(it.state == "firing") } }
        assertEquals("Payments", rule.folder)
        assertEquals("prometheus", rule.instances.single().labels["job"])
        // Grafana also writes other changes, such as "Normal (MissingSeries)" when a series goes away.
        val events = retry(60) { alerts.history(Instant.now().minusSeconds(900), Instant.now()).also { check(it.any { e -> e.state == "Alerting" }) } }
        assertTrue(events.map { it.rule }.toSet().containsAll(setOf("Targets up")) && events.all { it.rule in setOf("Targets up", "Bad query") })
        assertEquals(listOf("Deploy payment 1.4.2"), alerts.annotations(Instant.now().minusSeconds(3600), Instant.now()).map { it.text })
        assertEquals(emptyList<Any>(), alerts.silences())
        assertEquals("1 firing", session.children(null)[2].detail)

        // A rule with a broken query: its health, the error of its instance and its state history with the error.
        val bad = retry(120) { alerts.rules().single { it.name == "Bad query" }.also { check(it.health == "error") } }
        assertTrue(bad.error.orEmpty(), bad.error.orEmpty().contains("parse error"))
        assertTrue(bad.instances.single().error.orEmpty().contains("parse error"))
        assertEquals("error", bad.instances.single().state)
        assertEquals("badquery", alerts.ruleUids()["Bad query"])
        val badHistory = retry(60) { alerts.history(Instant.now().minusSeconds(900), Instant.now(), "Bad query").also { check(it.any { e -> e.error != null }) } }
        assertTrue(badHistory.all { it.rule == "Bad query" })
        assertEquals("Error", badHistory.first { it.error != null }.state)
        val errorAlerts = mcp("grafana_alerts", """{"rule":"Bad query","errors":true,"last":"1h"}""")
        val errorEvent = errorAlerts.getAsJsonArray("history").first().asJsonObject
        assertTrue(errorEvent.get("error").asString.contains("parse error"))
        assertEquals("Error", errorEvent.get("to").asString)
        assertTrue(errorAlerts.getAsJsonArray("rules").single().asJsonObject.getAsJsonArray("instances").single().asJsonObject.get("error").asString.contains("parse error"))
        assertEquals(1, mcp("grafana_alerts", """{"state":"firing"}""").get("firing").asInt)

        // An instant and a range query on a data source chosen by name, and the points of a panel.
        val instantUp = api.query(prometheus, "up", Instant.now().minusSeconds(300), Instant.now(), Duration.ofSeconds(15), instant = true)
        assertEquals("vector", instantUp.type)
        assertEquals(1, instantUp.series.single().points.size)
        assertTrue(runCatching { api.query(api.datasource("Loki"), "{app=\"payment\"}", start, now, Duration.ofSeconds(60), instant = false) }.exceptionOrNull() is IllegalArgumentException)
        val withPoints = mcp("grafana_dashboard", """{"dashboard":"pos","panels":["POS time"],"last":"35m","points":true}""")
        val values = withPoints.getAsJsonArray("panels").single().asJsonObject.getAsJsonArray("series").single().asJsonObject.getAsJsonArray("values")
        assertTrue(values.size() in 2..200)

        // The MCP tools of the dashboards and the alerts.
        assertEquals("POS Overview", mcp("grafana_dashboards", """{"query":"pos"}""").getAsJsonArray("dashboards").single().asJsonObject.get("title").asString)
        val run = mcp("grafana_dashboard", """{"dashboard":"POS Overview","variables":{"bank":"alpha"},"last":"35m","panels":["POS time","Targets up"]}""")
        val runPanels = run.getAsJsonArray("panels").map { it.asJsonObject }
        assertEquals(listOf("Targets up", "POS time"), runPanels.map { it.get("title").asString })
        assertEquals("1", runPanels[0].getAsJsonArray("series").single().asJsonObject.get("display").asString)
        assertTrue(runPanels[1].getAsJsonArray("series").single().asJsonObject.getAsJsonArray("gaps").any { it.asJsonObject.get("seconds").asLong >= 600 })
        assertEquals("Deploy payment 1.4.2", run.getAsJsonArray("annotations").single().asJsonObject.get("text").asString)
        assertTrue(runCatching { mcp("grafana_dashboard", """{"dashboard":"POS Overview","variables":{"nothing":"x"}}""") }.exceptionOrNull() is McpToolError)
        val firing = mcp("grafana_alerts", """{"state":"firing","last":"1h"}""")
        assertEquals(1, firing.get("firing").asInt)
        assertEquals("Targets up", firing.getAsJsonArray("rules").single().asJsonObject.get("name").asString)
        assertTrue(firing.getAsJsonArray("history").size() >= 1)
        assertEquals(1, mcp("grafana_annotations", """{"tags":["deploy"],"dashboard":"POS Overview"}""").get("total").asInt)

        checkSourceEditorUi(project, testRootDisposable, config, token, listOf(
          SourceTab.GRAFANA_DASHBOARD to board, SourceTab.GRAFANA_ALERTS to top[2],
          SourceTab.GRAFANA_QUERY to nodes.getValue("Prometheus"), SourceTab.LOGS to nodes.getValue("Loki")))
      }
    }
  }

  private companion object {
    /** A dashboard of the payments: a variable of Prometheus, a custom variable, each kind of panel, and a collapsed row. */
    val DASHBOARD = """{"folderUid":"payments","overwrite":true,"dashboard":{"uid":"pos","title":"POS Overview","tags":["payments"],
      "templating":{"list":[
        {"name":"job","type":"query","datasource":{"type":"prometheus","uid":"prom"},"query":{"query":"label_values(up, job)","refId":"A"},"current":{"text":"All","value":"${'$'}__all"},"includeAll":true},
        {"name":"bank","type":"custom","query":"alpha,beta","current":{"text":"alpha","value":"alpha"}}]},
      "panels":[
        {"id":1,"type":"row","title":"Health","gridPos":{"x":0,"y":0,"w":24,"h":1}},
        {"id":2,"type":"stat","title":"Targets up","gridPos":{"x":0,"y":1,"w":6,"h":4},"datasource":{"type":"prometheus","uid":"prom"},"targets":[{"refId":"A","expr":"sum(up{job=~\"${'$'}job\"})"}]},
        {"id":3,"type":"timeseries","title":"POS time","gridPos":{"x":6,"y":1,"w":18,"h":8},"datasource":{"type":"prometheus","uid":"vm"},"targets":[{"refId":"A","expr":"restudio_pos_duration_seconds{bank=~\"${'$'}bank\"}","legendFormat":"{{bank}}"}],"fieldConfig":{"defaults":{"unit":"s"}}},
        {"id":4,"type":"table","title":"Targets","gridPos":{"x":0,"y":9,"w":12,"h":6},"datasource":{"type":"prometheus","uid":"prom"},"targets":[{"refId":"A","expr":"up","instant":true}]},
        {"id":5,"type":"text","title":"Notes","gridPos":{"x":12,"y":9,"w":12,"h":6},"options":{"content":"Check the gateway."}},
        {"id":8,"type":"logs","title":"Payment logs","gridPos":{"x":0,"y":15,"w":24,"h":6},"datasource":{"type":"loki","uid":"loki"},"targets":[{"refId":"A","expr":"{app=\"payment\"}"}]},
        {"id":6,"type":"row","title":"Runtime","collapsed":true,"gridPos":{"x":0,"y":21,"w":24,"h":1},"panels":[
          {"id":7,"type":"gauge","title":"Heap","gridPos":{"x":0,"y":22,"w":8,"h":6},"datasource":{"type":"prometheus","uid":"prom"},"targets":[{"refId":"A","expr":"go_memstats_heap_inuse_bytes"}],"fieldConfig":{"defaults":{"unit":"bytes"}}}]}]}}"""

    /** A rule whose query does not parse, so each evaluation fails. */
    val BAD_RULE = """{"uid":"badquery","title":"Bad query","ruleGroup":"payments","folderUID":"payments","orgID":1,"condition":"C","for":"0s",
      "data":[{"refId":"A","relativeTimeRange":{"from":600,"to":0},"datasourceUid":"prom","model":{"expr":"sum(rate(up[5m]) by (","refId":"A","instant":true}},
              {"refId":"C","datasourceUid":"__expr__","model":{"type":"threshold","expression":"A","conditions":[{"evaluator":{"type":"gt","params":[0]}}],"refId":"C"}}],
      "noDataState":"NoData","execErrState":"Error","labels":{"team":"payments"},"annotations":{"summary":"Broken query"}}"""

    /** A rule that fires while Prometheus scrapes itself. */
    val RULE = """{"uid":"targetsup","title":"Targets up","ruleGroup":"payments","folderUID":"payments","orgID":1,"condition":"C","for":"0s",
      "data":[{"refId":"A","relativeTimeRange":{"from":600,"to":0},"datasourceUid":"prom","model":{"expr":"up","refId":"A","instant":true}},
              {"refId":"C","datasourceUid":"__expr__","model":{"type":"threshold","expression":"A","conditions":[{"evaluator":{"type":"gt","params":[0]}}],"refId":"C"}}],
      "noDataState":"NoData","execErrState":"Error","labels":{"team":"payments"},"annotations":{"summary":"A target is up"}}"""
  }

  private fun post(url: String, body: String, type: String) {
    val response = HttpClient.newHttpClient().send(
      HttpRequest.newBuilder(URI.create(url)).header("Content-Type", type).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
      HttpResponse.BodyHandlers.ofString())
    check(response.statusCode() in 200..299) { "$url: ${response.statusCode()} ${response.body()}" }
  }
}
