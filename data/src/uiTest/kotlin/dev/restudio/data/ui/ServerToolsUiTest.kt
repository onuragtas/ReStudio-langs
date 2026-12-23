package dev.restudio.data.ui

import com.intellij.driver.sdk.ui.components.common.codeEditor
import com.intellij.driver.sdk.ui.components.elements.comboBox
import com.intellij.driver.sdk.ui.components.elements.popupMenu
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/** The comparison of two schemas and the server editor of Redis. */
class ServerToolsUiTest {
  @Test
  fun comparesTwoSchemas() {
    val project = UiTestIde.newProject("compare")
    val source = ShopDatabase(project)
    val target = ShopDatabase(java.nio.file.Files.createDirectories(project.resolve("old")))
    source.execute("ALTER TABLE orders ADD COLUMN note TEXT")
    source.execute("CREATE TABLE invoices (id INTEGER PRIMARY KEY)")
    // The row of a connection also shows its file, so the connections have other names than the file.
    val connections = listOf(
      SeedConnection("ui-new", "current", "SQLITE", file = source.file.toString()),
      SeedConnection("ui-old", "archive", "SQLITE", file = target.file.toString()),
    )
    UiTestIde.run("comparesTwoSchemas", project, connections) {
      val tree = openDatabases()
      tree.open("current", "tables", "orders")
      tree.rightClickPath("current", fullMatch = false)
      ui.popupMenu().select("Compare Schemas…")
      val dialog = "//div[@class='MyDialog' or @class='FloatDialog']"
      val connection = ui.comboBox("($dialog//div[@class='ComboBox'])[1]")
      waitFor("The dialog opens", 30.seconds) { connection.present() }
      connection.selectItem("archive")
      val compare = ui.x("$dialog//div[@class='JButton' and @visible_text='Compare']")
      waitFor("The schemas are there", 30.seconds) { compare.component.isEnabled() }
      compare.click()
      waitFor("The differences show", 30.seconds) { ui.xx("$dialog//div[contains(@visible_text, '2 differences')]").list().isNotEmpty() }
      ScreenReference.paint(ui.x("$dialog//div[@class='JRootPane' or @class='DialogRootPane']"), UiTestIde.screenshotDir.resolve("schema-compare.png"))
      ui.x("$dialog//div[@class='JButton' and @visible_text='Open Script in Console']").click()
      waitFor("The console has the script", 30.seconds, getter = { runCatching { ui.codeEditor().text }.getOrDefault("") }) {
        "invoices" in it && "note" in it
      }
      check(target.tables() == listOf("orders")) { "The comparison changed the target: ${target.tables()}" }
    }
  }

  @Test
  fun redisServerShowsInfoClientsMemoryAndMessages() {
    assumeTrue(UiTestIde.docker, "Docker is off")
    val name = "restudio-ui-redis-server"
    val port = Docker.freePort()
    Docker.cleanup(name) {
      Docker.run("run", "-d", "--name", name, "-p", "127.0.0.1:$port:6379", "redis:7-alpine")
      Docker.waitForPort(port)
      fun redis(vararg command: String) = Docker.run("exec", name, "redis-cli", *command).trim()
      Docker.retry { redis("SET", "cart:1", "x".repeat(2000)) }
      redis("SET", "cart:2", "y")
      redis("CONFIG", "SET", "slowlog-log-slower-than", "0")
      val seed = SeedConnection("ui-redis", "cache", "REDIS", host = "127.0.0.1", port = port)
      UiTestIde.run("redisServer", UiTestIde.newProject("redis-server"), listOf(seed)) {
        val tree = openDatabases()
        tree.open("cache")
        tree.rightClickPath("cache", fullMatch = false)
        ui.popupMenu().select("Redis Server…")
        // The "Databases" tool window on the right leaves a narrow editor, so the test closes it.
        hideDatabases()
        val tabs = ui.x("//div[@class='EditorsSplitters']//div[@class='JBTabbedPane']")
        fun texts() = tabs.getAllTexts().map { it.text }
        fun openTab(title: String) = tabs.getAllTexts().first { it.text == title }.click()
        waitFor("The info has the version", 60.seconds) { texts().any { it == "redis_version" } }

        openTab("Slow Log")
        waitFor("The slow log has a command", 30.seconds) { texts().any { "cart" in it || "INFO" in it.uppercase() || "CONFIG" in it.uppercase() } }
        openTab("Clients")
        waitFor("The clients show", 30.seconds) { texts().any { it.startsWith("127.") || it.startsWith("172.") || it.startsWith("192.") } }

        openTab("Memory")
        val analyze = ui.x("//div[@class='EditorsSplitters']//div[@class='JButton' and @visible_text='Analyze']")
        analyze.click()
        waitFor("The biggest key shows", 60.seconds) { "cart:1" in texts() }
        ScreenReference.paint(ui.editors(), UiTestIde.screenshotDir.resolve("redis-memory.png"))

        openTab("Pub/Sub")
        ui.x("//div[@class='EditorsSplitters']//div[@class='JButton' and @visible_text='Subscribe']").click()
        waitFor("The message of another client shows", 30.seconds, interval = 1.seconds) {
          redis("PUBLISH", "news", "hello from redis")
          "hello from redis" in texts()
        }
      }
    }
  }
}
