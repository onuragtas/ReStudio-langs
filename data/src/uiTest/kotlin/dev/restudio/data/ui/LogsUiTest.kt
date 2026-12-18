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

  @Test
  fun graylogLogView() {
    assumeTrue(UiTestIde.docker, "Docker is off")
    val network = "restudio-ui-graylog"
    val names = listOf("restudio-ui-graylog-os", "restudio-ui-graylog-mongo", "restudio-ui-graylog")
    val web = Docker.freePort()
    val gelf = Docker.freePort()
    Docker.cleanup(names[2]) {
      Docker.cleanup(names[1]) {
        Docker.cleanup(names[0]) {
          Docker.run("network", "rm", network, check = false)
          Docker.run("network", "create", network)
          try {
            Docker.run("run", "-d", "--name", names[0], "--network", network, "-e", "discovery.type=single-node", "-e", "DISABLE_SECURITY_PLUGIN=true",
                       "-e", "DISABLE_INSTALL_DEMO_CONFIG=true", "-e", "OPENSEARCH_JAVA_OPTS=-Xms512m -Xmx512m", "opensearchproject/opensearch:2.19.2")
            Docker.run("run", "-d", "--name", names[1], "--network", network, "mongo:7.0")
            val sha = java.security.MessageDigest.getInstance("SHA-256").digest("admin".toByteArray()).joinToString("") { "%02x".format(it) }
            Docker.run("run", "-d", "--name", names[2], "--network", network, "-p", "127.0.0.1:$web:9000", "-p", "127.0.0.1:$gelf:12201",
                       "-e", "GRAYLOG_PASSWORD_SECRET=somepasswordpepper1234", "-e", "GRAYLOG_ROOT_PASSWORD_SHA2=$sha",
                       "-e", "GRAYLOG_HTTP_EXTERNAL_URI=http://127.0.0.1:$web/", "-e", "GRAYLOG_ELASTICSEARCH_HOSTS=http://${names[0]}:9200",
                       "-e", "GRAYLOG_MONGODB_URI=mongodb://${names[1]}:27017/graylog", "graylog/graylog:7.0")
            val api = "http://127.0.0.1:$web/api"
            val auth = "Basic " + java.util.Base64.getEncoder().encodeToString("admin:admin".toByteArray())
            // Graylog answers before its index set exists, and then an input request times out.
            Docker.retry(300) { check("\"status\":\"green\"" in graylog("GET", "$api/system/indexer/cluster/health", auth, null)) }
            Docker.retry(120) { check("\"default\":true" in graylog("GET", "$api/system/indices/index_sets", auth, null)) }
            Docker.retry(240) {
              graylog("POST", "$api/system/inputs", auth, """{"title":"gelf","type":"org.graylog2.inputs.gelf.tcp.GELFTCPInput","global":true,"configuration":{"bind_address":"0.0.0.0","port":12201,"recv_buffer_size":1048576,"number_worker_threads":2,"use_null_delimiter":true,"max_message_size":2097152}}""")
            }
            Docker.retry(120) { check("RUNNING" in graylog("GET", "$api/system/inputstates", auth, null)) }
            java.net.Socket("127.0.0.1", gelf).use { socket -> socket.getOutputStream().write(gelfLogs(1200)) }
            Docker.retry(90) { check("\"total_results\":1200" in graylog("GET", "$api/search/universal/relative?query=*&range=14400&limit=1", auth, null)) }
            val connection = SeedConnection("ui-graylog", "graylog", "Graylog", host = "127.0.0.1", port = web, user = "admin",
                                            login = "COMMAND", loginReference = "echo admin")
            UiTestIde.run("graylogLogView", UiTestIde.newProject("graylog"), listOf(connection)) {
              resizeIde(1440, 860)
              val tree = openDatabases()
              tree.open("graylog", "Default Stream")
              tree.doubleClickPath("graylog", "Default Stream", fullMatch = false)
              val table = ui.dataTable("//div[@class='EditorsSplitters']//div[@accessiblename='Log records']")
              waitFor("The log table shows records", 60.seconds, getter = { table.rowCount() }, checker = { it >= 50 })
              hideDatabases()
              Thread.sleep(2000)
              val window = "//div[@class='IdeFrameImpl']//div[@class='IdeRootPane']"
              ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("logs-graylog.png"))
              ui.codeEditor("//div[@class='EditorsSplitters']//div[@class='EditorComponentImpl' and (@accessiblename='Log query' or ../@accessiblename='Log query')]").text =
                "level:3"
              ui.action("Search").click()
              waitFor("The query finds only errors and warnings", 60.seconds, getter = { table.rowCount() }, checker = { it in 1..400 })
              table.clickCell(0, 1)
              // The detail table shows its row buttons for the selected row.
              ui.dataTable("//div[@class='EditorsSplitters']//div[@accessiblename='Record fields']").clickCell(8, 0)
              Thread.sleep(1000)
              ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("logs-graylog-query.png"))
              selectTab("Text")
              Thread.sleep(1500)
              ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("logs-graylog-trace.png"))
            }
          }
          finally {
            Docker.run("rm", "-f", names[2], names[1], names[0], check = false)
            Docker.run("network", "rm", network, check = false)
          }
        }
      }
    }
  }

  private fun graylog(method: String, url: String, auth: String, body: String?): String {
    // An HTTP/2 upgrade request with a body times out in Graylog, so the request uses HTTP/1.1.
    val request = HttpRequest.newBuilder(URI(url)).version(java.net.http.HttpClient.Version.HTTP_1_1).header("Authorization", auth).header("X-Requested-By", "test")
      .header("Content-Type", "application/json").header("Accept", "application/json")
      .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()).build()
    val response = client.send(request, HttpResponse.BodyHandlers.ofString())
    check(response.statusCode() < 300) { "$method $url: HTTP ${response.statusCode()} ${response.body().take(500)}" }
    return response.body()
  }

  /** GELF messages of a small shop over the last three hours, with the null byte after each. */
  private fun gelfLogs(count: Int): ByteArray {
    val random = Random(11)
    val services = listOf("checkout", "payments", "catalog", "auth", "gateway")
    val now = Instant.now()
    val out = java.io.ByteArrayOutputStream()
    repeat(count) { index ->
      val roll = random.nextInt(100)
      val level = when { roll < 4 -> 3; roll < 12 -> 4; roll < 25 -> 7; else -> 6 }
      val service = services[random.nextInt(services.size)]
      val message = when (level) {
        3 -> "Order ${1000 + index} failed: ${listOf("connection refused by payment provider", "timeout after 3000 ms", "deadlock found when trying to get lock")[index % 3]}"
        4 -> "Slow query in $service: ${200 + random.nextInt(2000)} ms"
        7 -> "Cache lookup key=product:${random.nextInt(900)} hit=${random.nextBoolean()}"
        else -> "${listOf("GET", "POST")[random.nextInt(2)]} /api/${listOf("cart", "orders", "products")[random.nextInt(3)]} 200"
      }
      val full = if (level == 3) "$message\ngoroutine 42 [running]:\nmain.(*OrderService).Place(0xc000124000)\n\t/app/internal/order/service.go:${40 + index % 50} +0x1d\nmain.handler()\n\t/app/cmd/api/main.go:27 +0x65" else ""
      val time = now.minusSeconds((random.nextDouble() * 3 * 3600).toLong())
      val json = buildString {
        append("{\"version\":\"1.1\",\"host\":\"node-${random.nextInt(3) + 1}\",\"short_message\":\"$message\",\"level\":$level,")
        if (full.isNotEmpty()) append("\"full_message\":\"${full.replace("\n", "\\n").replace("\t", "\\t")}\",")
        append("\"_service\":\"$service\",\"_trace_id\":\"%016x\",\"_http_status\":${if (level == 3) 500 else 200},".format(random.nextLong()))
        append("\"timestamp\":${time.toEpochMilli() / 1000.0}}")
      }
      out.write(json.toByteArray())
      out.write(0)
    }
    return out.toByteArray()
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
