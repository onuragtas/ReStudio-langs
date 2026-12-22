package dev.restudio.data.ui

import com.intellij.driver.sdk.ui.components.elements.textComponent
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.Base64
import kotlin.time.Duration.Companion.seconds

/**
 * A Grafana connection in the Databases tool window: the metric view of a VictoriaMetrics data source with a gap in a
 * series, and the log view of a Loki data source. The IDE uses the token of a Viewer service account.
 */
class GrafanaUiTest {
  private val client = HttpClient.newHttpClient()

  @Test
  fun grafanaMetricsAndLogs() {
    assumeTrue(UiTestIde.docker, "Docker is off")
    val network = "restudio-ui-grafana-net"
    val names = listOf("restudio-ui-grafana", "restudio-ui-grafana-vm", "restudio-ui-grafana-loki")
    val grafanaPort = Docker.freePort()
    val vmPort = Docker.freePort()
    val lokiPort = Docker.freePort()
    names.forEach { Docker.run("rm", "-f", it, check = false) }
    Docker.run("network", "rm", network, check = false)
    try {
      Docker.run("network", "create", network)
      Docker.run("run", "-d", "--name", names[1], "--network", network, "-p", "127.0.0.1:$vmPort:8428", "victoriametrics/victoria-metrics:v1.159.0")
      Docker.run("run", "-d", "--name", names[2], "--network", network, "-p", "127.0.0.1:$lokiPort:3100", "grafana/loki:3.6.24")
      Docker.run("run", "-d", "--name", names[0], "--network", network, "-p", "127.0.0.1:$grafanaPort:3000",
                 "-e", "GF_SECURITY_ADMIN_PASSWORD=secret", "grafana/grafana:13.3.3")
      val grafana = "http://127.0.0.1:$grafanaPort"
      val admin = "Basic " + Base64.getEncoder().encodeToString("admin:secret".toByteArray())
      Docker.retry(180) { check("\"ok\"" in http("GET", "$grafana/api/health", null, admin)) }
      Docker.retry(60) {
        http("POST", "$grafana/api/datasources", """{"name":"VictoriaMetrics","uid":"vm","type":"prometheus","url":"http://${names[1]}:8428","access":"proxy","isDefault":true}""", admin)
      }
      http("POST", "$grafana/api/datasources", """{"name":"Loki","uid":"loki","type":"loki","url":"http://${names[2]}:3100","access":"proxy"}""", admin)
      val account = Regex("\"id\":(\\d+)").find(http("POST", "$grafana/api/serviceaccounts", """{"name":"ide","role":"Viewer"}""", admin))!!.groupValues[1]
      val token = Regex("\"key\":\"([^\"]+)\"").find(http("POST", "$grafana/api/serviceaccounts/$account/tokens", """{"name":"ide"}""", admin))!!.groupValues[1]

      // The POS payment time of two banks over the last hour. One bank stops sending for 15 minutes.
      val now = Instant.now()
      val start = now.minusSeconds(3600)
      val lines = (0..60).flatMap { minute ->
        val time = start.plusSeconds(minute * 60L).toEpochMilli()
        listOfNotNull(
          "pos_payment_duration_seconds{bank=\"alpha\"} ${0.35 + 0.15 * kotlin.math.sin(minute / 6.0)} $time".takeIf { minute !in 30..44 },
          "pos_payment_duration_seconds{bank=\"beta\"} ${0.55 + 0.1 * kotlin.math.cos(minute / 8.0)} $time",
        )
      }.joinToString("\n")
      Docker.retry(60) { http("POST", "http://127.0.0.1:$vmPort/api/v1/import/prometheus", lines, null, "text/plain") }
      val nanos = (now.toEpochMilli() - 120_000) * 1_000_000
      val logs = (0 until 30).joinToString(",") { i ->
        val level = if (i % 5 == 0) "error" else "info"
        val message = if (level == "error") "pos timeout" else "payment approved"
        """{"stream":{"app":"payment","level":"$level"},"values":[["${nanos + i * 1_000_000_000L}","{\"message\":\"$message\",\"bank\":\"alpha\",\"order\":${1000 + i}}"]]}"""
      }
      Docker.retry(120) { http("POST", "http://127.0.0.1:$lokiPort/loki/api/v1/push", """{"streams":[$logs]}""", null) }
      // A dashboard, a rule that fires for one bank, and a deploy annotation.
      http("POST", "$grafana/api/folders", """{"title":"Payments","uid":"payments"}""", admin)
      http("POST", "$grafana/api/dashboards/db", DASHBOARD, admin)
      http("POST", "$grafana/api/v1/provisioning/alert-rules", RULE, admin)
      http("POST", "$grafana/api/v1/provisioning/alert-rules", BAD_RULE, admin)
      http("PUT", "$grafana/api/v1/provisioning/folder/payments/rule-groups/payments", """{"interval":10,"rules":[]}""", admin)
      http("POST", "$grafana/api/annotations", """{"dashboardUID":"pos","time":${now.minusSeconds(1500).toEpochMilli()},"tags":["deploy"],"text":"Deploy payment 1.4.2"}""", admin)

      val connection = SeedConnection("ui-grafana", "grafana", "Grafana", host = "127.0.0.1", port = grafanaPort,
                                      login = "COMMAND", loginReference = "echo $token")
      UiTestIde.run("grafanaMetricsAndLogs", UiTestIde.newProject("grafana"), listOf(connection)) {
        resizeIde(1440, 860)
        val tree = openDatabases()
        tree.open("grafana", "Data sources", "VictoriaMetrics")
        tree.doubleClickPath("grafana", "Data sources", "VictoriaMetrics", fullMatch = false)
        ui.textComponent("//div[@class='EditorsSplitters']//div[@accessiblename='Metric query']").text = "pos_payment_duration_seconds"
        ui.action("Run Query").click()
        val series = ui.dataTable("//div[@class='EditorsSplitters']//div[@accessiblename='Series']")
        waitFor("The series table shows both banks", 60.seconds, getter = { series.rowCount() }, checker = { it == 2 })
        hideDatabases()
        Thread.sleep(2000)
        val window = "//div[@class='IdeFrameImpl']//div[@class='IdeRootPane']"
        ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("grafana-metrics.png"))

        openDatabases().doubleClickPath("grafana", "Data sources", "Loki", fullMatch = false)
        val records = ui.dataTable("//div[@class='EditorsSplitters']//div[@accessiblename='Log records']")
        waitFor("The log table shows the Loki records", 60.seconds, getter = { records.rowCount() }, checker = { it == 30 })
        hideDatabases()
        Thread.sleep(2000)
        ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("grafana-loki.png"))

        val databases = openDatabases()
        databases.open("grafana", "Dashboards", "Payments", "POS Overview")
        databases.doubleClickPath("grafana", "Dashboards", "Payments", "POS Overview", fullMatch = false)
        waitFor("The dashboard shows its panels", 60.seconds) {
          ui.xx("//div[@class='EditorsSplitters']//div[@accessiblename='Panel POS time']").list().isNotEmpty() &&
          ui.xx("//div[@class='EditorsSplitters']//div[@accessiblename='Metric chart']").list().isNotEmpty()
        }
        hideDatabases()
        Thread.sleep(3000)
        ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("grafana-dashboard.png"))

        openDatabases().doubleClickPath("grafana", "Alerts", fullMatch = false)
        val rules = ui.dataTable("//div[@class='EditorsSplitters']//div[@class='JBTable' and @accessiblename='Rules']")
        waitFor("The alerts view shows the firing rule and the broken rule", 120.seconds, getter = { rules.rowCount() to rules.getValueAt(0, 0) },
                checker = { it.first == 2 && it.second == "firing" })
        hideDatabases()
        Thread.sleep(1500)
        ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("grafana-alerts.png"))
        selectTab("Firing (2)")
        Thread.sleep(1500)
        ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("grafana-firing.png"))
        selectTab("History")
        Thread.sleep(1500)
        ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("grafana-history.png"))
      }
    }
    finally {
      names.forEach { Docker.run("rm", "-f", it, check = false) }
      Docker.run("network", "rm", network, check = false)
    }
  }

  private companion object {
    val DASHBOARD = """{"folderUid":"payments","overwrite":true,"dashboard":{"uid":"pos","title":"POS Overview","tags":["payments"],
      "time":{"from":"now-1h","to":"now"},
      "templating":{"list":[{"name":"bank","label":"Bank","type":"custom","query":"alpha,beta","current":{"text":"All","value":"${'$'}__all"},"includeAll":true}]},
      "panels":[
        {"id":2,"type":"stat","title":"Average time","gridPos":{"x":0,"y":0,"w":6,"h":5},"datasource":{"type":"prometheus","uid":"vm"},
         "targets":[{"refId":"A","expr":"avg(pos_payment_duration_seconds{bank=~\"${'$'}bank\"})"}],"fieldConfig":{"defaults":{"unit":"s"}}},
        {"id":3,"type":"timeseries","title":"POS time","gridPos":{"x":6,"y":0,"w":18,"h":9},"datasource":{"type":"prometheus","uid":"vm"},
         "targets":[{"refId":"A","expr":"pos_payment_duration_seconds{bank=~\"${'$'}bank\"}","legendFormat":"{{bank}}"}],"fieldConfig":{"defaults":{"unit":"s"}}},
        {"id":4,"type":"text","title":"Runbook","gridPos":{"x":0,"y":5,"w":6,"h":4},"options":{"content":"A slow bank: check the gateway and the timeouts."}},
        {"id":5,"type":"logs","title":"Payment errors","gridPos":{"x":0,"y":9,"w":24,"h":7},"datasource":{"type":"loki","uid":"loki"},
         "targets":[{"refId":"A","expr":"{app=\"payment\", level=\"error\"}"}]}]}}"""

    val BAD_RULE = """{"uid":"badquery","title":"Bad query","ruleGroup":"payments","folderUID":"payments","orgID":1,"condition":"C","for":"0s",
      "data":[{"refId":"A","relativeTimeRange":{"from":600,"to":0},"datasourceUid":"vm","model":{"expr":"sum(rate(pos_payment_duration_seconds[5m]) by (","refId":"A","instant":true}},
              {"refId":"C","datasourceUid":"__expr__","model":{"type":"threshold","expression":"A","conditions":[{"evaluator":{"type":"gt","params":[0]}}],"refId":"C"}}],
      "noDataState":"OK","execErrState":"Error","labels":{"team":"payments"},"annotations":{"summary":"The query of the POS rule is broken"}}"""

    val RULE = """{"uid":"slowpos","title":"Slow POS","ruleGroup":"payments","folderUID":"payments","orgID":1,"condition":"C","for":"0s",
      "data":[{"refId":"A","relativeTimeRange":{"from":600,"to":0},"datasourceUid":"vm","model":{"expr":"pos_payment_duration_seconds","refId":"A","instant":true}},
              {"refId":"C","datasourceUid":"__expr__","model":{"type":"threshold","expression":"A","conditions":[{"evaluator":{"type":"gt","params":[0.5]}}],"refId":"C"}}],
      "noDataState":"OK","execErrState":"Error","labels":{"team":"payments"},"annotations":{"summary":"The POS of a bank is slow"}}"""
  }

  private fun http(method: String, url: String, body: String?, auth: String?, type: String = "application/json"): String {
    val builder = HttpRequest.newBuilder(URI(url)).header("Content-Type", type)
    auth?.let { builder.header("Authorization", it) }
    val request = builder.method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()).build()
    val response = client.send(request, HttpResponse.BodyHandlers.ofString())
    check(response.statusCode() < 300) { "$method $url: HTTP ${response.statusCode()} ${response.body().take(500)}" }
    return response.body()
  }
}
