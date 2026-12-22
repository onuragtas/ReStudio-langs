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
        val nodes = session.children(null).associateBy { it.name }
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
        checkSourceEditorUi(project, testRootDisposable, config, token, listOf(
          SourceTab.GRAFANA_QUERY to nodes.getValue("Prometheus"), SourceTab.LOGS to nodes.getValue("Loki")))
      }
    }
  }

  private fun post(url: String, body: String, type: String) {
    val response = HttpClient.newHttpClient().send(
      HttpRequest.newBuilder(URI.create(url)).header("Content-Type", type).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
      HttpResponse.BodyHandlers.ofString())
    check(response.statusCode() in 200..299) { "$url: ${response.statusCode()} ${response.body()}" }
  }
}
