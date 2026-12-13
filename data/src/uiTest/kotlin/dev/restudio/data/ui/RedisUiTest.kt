package dev.restudio.data.ui

import com.intellij.driver.sdk.ui.components.common.ideFrame
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/** The Redis key editor against Redis in Docker. It runs only with `-Prestudio.data.docker=true`. */
class RedisUiTest {
  @Test
  fun hashKeyEditorAddsFieldAndSetsTtl() {
    assumeTrue(UiTestIde.docker, "Docker is off")
    val name = "restudio-ui-redis"
    val port = Docker.freePort()
    Docker.cleanup(name) {
      Docker.run("run", "-d", "--name", name, "-p", "127.0.0.1:$port:6379", "redis:7-alpine")
      Docker.waitForPort(port)
      Docker.retry { Docker.run("exec", name, "redis-cli", "HSET", "uihash", "a", "1", "b", "2") }
      val redis = SeedConnection("ui-redis", "cache", "REDIS", host = "127.0.0.1", port = port)
      UiTestIde.run("hashKeyEditorAddsFieldAndSetsTtl", UiTestIde.newProject("redis"), listOf(redis)) {
        val tree = openDatabases()
        tree.open("cache", "uihash")
        tree.doubleClickPath("cache", "uihash", fullMatch = false)
        waitRows(ui.editorTable(), 2)

        ideFrame { action("Add Item…").click() }
        ui.dialog(title = "New Hash Item") {
          x("//div[@class='JBTextField']").enterTextOnly("c")
          x("//div[@class='JBTextArea']").enterTextOnly("3")
          okButton.click()
        }
        waitFor("Redis has the new field", 30.seconds) { Docker.run("exec", name, "redis-cli", "HGET", "uihash", "c").trim() == "3" }
        waitRows(ui.editorTable(), 3)

        ideFrame { action("Set TTL…").click() }
        ui.dialog(title = "Set TTL") {
          x("//div[@class='JTextField' or @class='JBTextField']").enterTextOnly("600")
          okButton.click()
        }
        waitFor("The key has a TTL", 30.seconds) { (Docker.run("exec", name, "redis-cli", "TTL", "uihash").trim().toIntOrNull() ?: -1) > 0 }
      }
    }
  }
}
