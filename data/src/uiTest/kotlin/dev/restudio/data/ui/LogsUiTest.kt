package dev.restudio.data.ui

import com.intellij.driver.client.Remote
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.ui.components.common.codeEditor
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

@Remote("javax.swing.JTabbedPane")
interface RemoteTabbedPane {
  fun indexOfTab(title: String): Int
  fun setSelectedIndex(index: Int)
}

/**
 * The log view on a Kibana data view: the table, the histogram, the field list, a query and a filter. The test runs
 * only with `-Prestudio.data.docker=true`.
 */
class LogsUiTest {
  @Test
  fun kibanaLogView() {
    assumeTrue(UiTestIde.docker, "Docker is off")
    val network = "restudio-ui-logs"
    val elastic = "restudio-ui-logs-es"
    val kibana = "restudio-ui-logs-kibana"
    val esPort = Docker.freePort()
    val kibanaPort = Docker.freePort()
    Docker.cleanup(kibana) {
      Docker.cleanup(elastic) {
        Docker.run("network", "rm", network, check = false)
        Docker.run("network", "create", network)
        try {
          Docker.run("run", "-d", "--name", elastic, "--network", network, "--network-alias", "es", "-p", "127.0.0.1:$esPort:9200",
                     "-e", "discovery.type=single-node", "-e", "xpack.security.enabled=false", "-e", "ES_JAVA_OPTS=-Xms512m -Xmx512m",
                     "elasticsearch:9.5.7")
          Docker.run("run", "-d", "--name", kibana, "--network", network, "-p", "127.0.0.1:$kibanaPort:5601",
                     "-e", "ELASTICSEARCH_HOSTS=http://es:9200", "kibana:9.5.7")
          val es = "http://127.0.0.1:$esPort"
          Docker.retry(180) { http("GET", "$es/_cluster/health?wait_for_status=yellow&timeout=5s", null) }
          http("POST", "$es/_bulk?refresh=true", sampleLogs(1500), "application/x-ndjson")
          val kibanaUrl = "http://127.0.0.1:$kibanaPort"
          Docker.retry(240) { check("\"available\"" in http("GET", "$kibanaUrl/api/status", null)) }
          http("POST", "$kibanaUrl/api/data_views/data_view",
               """{"data_view":{"title":"logs-*","name":"Application logs","timeFieldName":"@timestamp"}}""")
          val connection = SeedConnection("ui-kibana", "observability", "Kibana / OpenSearch Dashboards", host = "127.0.0.1", port = kibanaPort)
          UiTestIde.run("kibanaLogView", UiTestIde.newProject("logs"), listOf(connection)) {
            resizeIde(1440, 860)
            val tree = openDatabases()
            tree.open("observability", "Data Views", "Application logs")
            tree.doubleClickPath("observability", "Data Views", "Application logs", fullMatch = false)
            val table = ui.dataTable("//div[@class='EditorsSplitters']//div[@accessiblename='Log records']")
            waitFor("The log table shows records", 60.seconds, getter = { table.rowCount() }, checker = { it >= 100 })
            hideDatabases()
            Thread.sleep(2000)
            val window = "//div[@class='IdeFrameImpl']//div[@class='IdeRootPane']"
            ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("logs-kibana.png"))

            ui.codeEditor("//div[@class='EditorsSplitters']//div[@class='EditorComponentImpl' and (@accessiblename='Log query' or ../@accessiblename='Log query')]").text =
              "log.level:error or log.level:warn"
            ui.action("Search").click()
            waitFor("The query finds only errors and warnings", 60.seconds, getter = { table.rowCount() }, checker = { it in 1..400 })
            table.clickCell(2, 1)
            Thread.sleep(1500)
            ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("logs-kibana-query.png"))

            // The patterns of the loaded records.
            selectTab("Patterns")
            Thread.sleep(1500)
            ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("logs-kibana-patterns.png"))
            selectTab("Records")

            ui.x("//div[@class='EditorsSplitters']//div[@visible_text='Add filter']").click()
            Thread.sleep(1500)
            ScreenReference.paint(ui.x("//div[@title='Add Filter']//div[@class='DialogRootPane']"), UiTestIde.screenshotDir.resolve("logs-filter-dialog.png"))
            ui.x("//div[@title='Add Filter']//div[@class='JButton' and @visible_text='Cancel']").click()
          }
        }
        finally {
          Docker.run("rm", "-f", kibana, check = false)
          Docker.run("network", "rm", network, check = false)
        }
      }
    }
  }

  /** Selects the tab [title] of the tabbed pane in the log view that has it. */
  private fun com.intellij.driver.client.Driver.selectTab(title: String) {
    val panes = ui.xx("//div[@class='EditorsSplitters']//div[@class='JBTabbedPane']").list()
    withContext(OnDispatcher.EDT) {
      for (pane in panes) {
        val tabs = cast(pane.component, RemoteTabbedPane::class)
        val index = tabs.indexOfTab(title)
        if (index >= 0) tabs.setSelectedIndex(index)
      }
    }
  }

  private val client = HttpClient.newHttpClient()

  private fun http(method: String, url: String, body: String?, type: String = "application/json"): String {
    val request = HttpRequest.newBuilder(URI(url)).header("kbn-xsrf", "true").header("Content-Type", type)
      .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()).build()
    val response = client.send(request, HttpResponse.BodyHandlers.ofString())
    check(response.statusCode() < 300) { "$method $url: HTTP ${response.statusCode()} ${response.body().take(500)}" }
    return response.body()
  }

  /** Log records of a small shop over the last three hours, in the bulk format. */
  private fun sampleLogs(count: Int): String {
    val random = Random(7)
    val services = listOf("checkout", "payments", "catalog", "auth", "gateway")
    val paths = listOf("/api/cart", "/api/orders", "/api/products", "/api/login", "/api/payments/charge", "/health")
    val now = Instant.now()
    val builder = StringBuilder()
    repeat(count) { index ->
      val roll = random.nextInt(100)
      val level = when {
        roll < 4 -> "error"
        roll < 12 -> "warn"
        roll < 25 -> "debug"
        else -> "info"
      }
      val service = services[random.nextInt(services.size)]
      val path = paths[random.nextInt(paths.size)]
      val status = when (level) { "error" -> 500; "warn" -> listOf(404, 429, 409)[random.nextInt(3)]; else -> 200 }
      val trace = "%016x".format(random.nextLong())
      val time = now.minusSeconds((random.nextDouble() * 3 * 3600).toLong())
      val message = when (level) {
        "error" -> "Request failed: ${listOf("connection refused by payment provider", "timeout after 3000 ms", "NullPointerException in OrderService")[index % 3]}"
        "warn" -> "Slow response from $service: ${200 + random.nextInt(2000)} ms"
        "debug" -> "Cache lookup key=product:${random.nextInt(900)} hit=${random.nextBoolean()}"
        else -> "${listOf("GET", "POST", "PUT")[random.nextInt(3)]} $path $status"
      }
      val stack = if (level == "error") ",\"error\":{\"type\":\"java.lang.IllegalStateException\",\"stack_trace\":\"java.lang.IllegalStateException: $message\\n\\tat com.example.shop.$service.OrderService.place(OrderService.java:${40 + index % 60})\\n\\tat com.example.shop.$service.OrderController.create(OrderController.java:27)\"}" else ""
      builder.append("{\"create\":{\"_index\":\"logs-shop-default\"}}\n")
      builder.append("{\"@timestamp\":\"$time\",\"log\":{\"level\":\"$level\",\"logger\":\"com.example.shop.$service\"},\"message\":\"$message\",")
      builder.append("\"service\":{\"name\":\"$service\",\"version\":\"1.${random.nextInt(4)}.0\"},\"host\":{\"name\":\"node-${random.nextInt(3) + 1}\"},")
      builder.append("\"trace\":{\"id\":\"$trace\"},\"http\":{\"request\":{\"method\":\"GET\"},\"response\":{\"status_code\":$status}},")
      builder.append("\"url\":{\"path\":\"$path\"},\"event\":{\"duration\":${random.nextInt(5_000_000)}},\"user\":{\"id\":\"u-${random.nextInt(50)}\"}$stack}\n")
    }
    return builder.toString()
  }
}
