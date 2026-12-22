package dev.restudio.data.ui

import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Base64
import kotlin.time.Duration.Companion.seconds

/**
 * A RabbitMQ connection in the Databases tool window, with the views of the management UI: the overview with its
 * charts, the queue list, a queue with its messages, and the connections. PerfTest sends and takes messages, so the
 * charts and the connections have data.
 */
class RabbitUiTest {
  private val client = HttpClient.newHttpClient()

  @Test
  fun rabbitManagementViews() {
    assumeTrue(UiTestIde.docker, "Docker is off")
    val network = "restudio-ui-rabbit-net"
    val names = listOf("restudio-ui-rabbit", "restudio-ui-rabbit-perf")
    val port = Docker.freePort()
    names.forEach { Docker.run("rm", "-f", it, check = false) }
    Docker.run("network", "rm", network, check = false)
    try {
      Docker.run("network", "create", network)
      Docker.run("run", "-d", "--name", names[0], "--hostname", "rabbit", "--network", network, "-p", "127.0.0.1:$port:15672",
                 "-e", "RABBITMQ_DEFAULT_USER=admin", "-e", "RABBITMQ_DEFAULT_PASS=secret", "rabbitmq:4-management")
      val api = "http://127.0.0.1:$port/api"
      val admin = "Basic " + Base64.getEncoder().encodeToString("admin:secret".toByteArray())
      Docker.retry(120) { check("rabbitmq_version" in http("GET", "$api/overview", null, admin)) }
      http("PUT", "$api/queues/%2F/orders", """{"durable":true,"arguments":{"x-dead-letter-exchange":"dlx","x-message-ttl":3600000}}""", admin)
      http("PUT", "$api/exchanges/%2F/shop", """{"type":"topic","durable":true}""", admin)
      http("POST", "$api/bindings/%2F/e/shop/q/orders", """{"routing_key":"order.*"}""", admin)
      (1..3).forEach { id ->
        http("POST", "$api/exchanges/%2F/shop/publish",
             """{"properties":{"content_type":"application/json"},"routing_key":"order.paid","payload":"{\"order\":$id,\"bank\":\"alpha\",\"amount\":${id * 125}}","payload_encoding":"string"}""", admin)
      }
      // Two producers and one slower consumer, so the queue grows and the rates differ.
      Docker.run("run", "-d", "--name", names[1], "--network", network, "pivotalrabbitmq/perf-test:2.23.0",
                 "--uri", "amqp://admin:secret@${names[0]}:5672", "-x", "2", "-y", "1", "--rate", "15", "--consumer-rate", "20",
                 "-u", "payments", "--auto-delete", "false", "--queue-args", "x-queue-type=quorum", "-f", "persistent", "-s", "512")
      Docker.retry(120) { check("\"payments\"" in http("GET", "$api/queues/%2F", null, admin)) }

      val connection = SeedConnection("ui-rabbit", "rabbit", "RabbitMQ", host = "127.0.0.1", port = port, user = "admin",
                                      login = "COMMAND", loginReference = "echo secret")
      UiTestIde.run("rabbitManagementViews", UiTestIde.newProject("rabbit"), listOf(connection)) {
        resizeIde(1440, 860)
        val window = "//div[@class='IdeFrameImpl']//div[@class='IdeRootPane']"
        val tree = openDatabases()
        tree.open("rabbit")
        tree.doubleClickPath("rabbit", "Overview", fullMatch = false)
        val nodes = ui.dataTable("//div[@class='EditorsSplitters']//div[@class='JBTable' and @accessiblename='Nodes']")
        waitFor("The overview shows the node", 60.seconds, getter = { nodes.rowCount() }, checker = { it == 1 })
        hideDatabases()
        // The charts need some samples. The broker takes one every five seconds.
        Thread.sleep(40_000)
        ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("rabbit-overview.png"))

        val databases = openDatabases()
        databases.open("rabbit", "/")
        databases.doubleClickPath("rabbit", "/", "queues", fullMatch = false)
        val queues = ui.dataTable("//div[@class='EditorsSplitters']//div[@class='JBTable' and @accessiblename='queues (/)']")
        waitFor("The queue list shows both queues", 60.seconds, getter = { queues.rowCount() }, checker = { it == 2 })
        hideDatabases()
        Thread.sleep(1500)
        ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("rabbit-queues.png"))

        val queueTree = openDatabases()
        queueTree.open("rabbit", "/", "queues", "payments")
        queueTree.doubleClickPath("rabbit", "/", "queues", "payments", fullMatch = false)
        val fields = ui.dataTable("//div[@class='EditorsSplitters']//div[@class='JBTable' and @accessiblename='Overview']")
        waitFor("The queue shows its fields", 60.seconds, getter = { fields.rowCount() }, checker = { it >= 6 })
        hideDatabases()
        Thread.sleep(3000)
        ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("rabbit-queue.png"))
        selectTab("Consumers (1)")
        Thread.sleep(1500)
        ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("rabbit-consumers.png"))

        openDatabases().doubleClickPath("rabbit", "/", "queues", "orders", fullMatch = false)
        hideDatabases()
        Thread.sleep(1500)
        selectTab("Get messages")
        ui.x("//div[@class='EditorsSplitters']//div[@class='JButton' and @visible_text='Get Messages']").click()
        val messages = ui.dataTable("//div[@class='EditorsSplitters']//div[@class='JBTable' and @accessiblename='Get messages']")
        waitFor("The messages come back", 60.seconds, getter = { messages.rowCount() }, checker = { it == 3 })
        Thread.sleep(1500)
        ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("rabbit-get.png"))

        openDatabases().doubleClickPath("rabbit", "Connections", fullMatch = false)
        val connections = ui.dataTable("//div[@class='EditorsSplitters']//div[@class='JBTable' and @accessiblename='Connections']")
        waitFor("The connections of PerfTest show", 60.seconds, getter = { connections.rowCount() }, checker = { it >= 2 })
        hideDatabases()
        Thread.sleep(1500)
        ScreenReference.paint(ui.x(window), UiTestIde.screenshotDir.resolve("rabbit-connections.png"))
      }
    }
    finally {
      names.forEach { Docker.run("rm", "-f", it, check = false) }
      Docker.run("network", "rm", network, check = false)
    }
  }

  private fun http(method: String, url: String, body: String?, auth: String?): String {
    val builder = HttpRequest.newBuilder(URI(url)).header("Content-Type", "application/json")
    auth?.let { builder.header("Authorization", it) }
    val request = builder.method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()).build()
    val response = client.send(request, HttpResponse.BodyHandlers.ofString())
    check(response.statusCode() < 300) { "$method $url: HTTP ${response.statusCode()} ${response.body().take(500)}" }
    return response.body()
  }
}
