package dev.restudio.data.ui

import com.intellij.driver.sdk.ui.components.elements.JComboBoxUiComponent
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.components.elements.popupMenu
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.seconds

/** Applies an environment from two Consul servers in Docker, one for test and one for production. */
class ConsulUiTest {
  @Test
  fun appliesEnvironmentsOfTwoServers() {
    assumeTrue(UiTestIde.docker, "Docker is off")
    val names = listOf("test", "prod")
    val ports = names.associateWith { Docker.freePort() }
    fun container(name: String) = "restudio-ui-consul-$name"
    Docker.cleanup(container("test")) {
      Docker.cleanup(container("prod")) {
        for (name in names) {
          Docker.run("run", "-d", "--name", container(name), "-p", "127.0.0.1:${ports.getValue(name)}:8500", "hashicorp/consul:1.20")
          Docker.waitForPort(ports.getValue(name))
          fun put(key: String, value: String) = Docker.retry { Docker.run("exec", container(name), "consul", "kv", "put", key, value) }
          put("team/shop-api/$name/appsettings.json", "{\"environment\": \"$name\"}")
          put("team/shop-api/$name/config/extra.json", "{\"extra\": \"$name\"}")
          put("team/other/$name/appsettings.json", "{}")
        }
        val project: Path = UiTestIde.newProject("consul")
        val api = project.resolve("src/ShopApi").createDirectories()
        api.resolve("appsettings.json").writeText("{\"environment\": \"local\"}")
        // Git ignores one of the files, so the dialog warns only about the other one.
        project.resolve(".gitignore").writeText("extra.json\n")
        check(ProcessBuilder("git", "init", "-q", project.toString()).start().waitFor() == 0)
        val connections = names.map { SeedConnection("ui-consul-$it", "consul-$it", "CONSUL", host = "127.0.0.1", port = ports.getValue(it)) }
        UiTestIde.run("appliesEnvironmentsOfTwoServers", project, connections) {
          val tree = openDatabases()
          tree.open("consul-test", "team", "shop-api", "test", "appsettings.json")
          tree.rightClickPath("consul-test", "team", "shop-api", "test", fullMatch = false)
          ui.popupMenu().select("Apply Environment…")
          ui.dialog(title = "Apply Environment") {
            waitFor("The table has the files", 30.seconds) { dataTable("//div[@class='JBTable']").rowCount() == 2 }
            waitFor("The dialog warns about the file that Git can take", 30.seconds) {
              val warning = xx("//div[contains(@visible_text, 'A commit can take')]").list()
              warning.isNotEmpty() && warning.none { text -> text.hasSubtext("extra.json") }
            }
            ScreenReference.paint(x("//div[@class='DialogRootPane']"), UiTestIde.screenshotDir.resolve("consul-apply.png"))
            pressButton("Apply")
          }
          waitFor("The project has the test file", 30.seconds) { api.resolve("appsettings.json").readText() == "{\"environment\": \"test\"}" }
          assertEquals("{\"extra\": \"test\"}", api.resolve("config/extra.json").readText())

          // The other server gives the production environment in the same dialog.
          tree.rightClickPath("consul-prod", fullMatch = false)
          ui.popupMenu().select("Apply Environment…")
          ui.dialog(title = "Apply Environment") {
            waitFor("The table has the files", 30.seconds) { dataTable("//div[@class='JBTable']").rowCount() == 2 }
            x("(//div[@class='ComboBox'])[2]", JComboBoxUiComponent::class.java).selectItem("prod · consul-prod")
            waitFor("The dialog warns about production", 30.seconds) { xx("//div[contains(@visible_text, 'production')]").list().isNotEmpty() }
            waitFor("The table has the files", 30.seconds) { dataTable("//div[@class='JBTable']").rowCount() == 2 }
            ScreenReference.paint(x("//div[@class='DialogRootPane']"), UiTestIde.screenshotDir.resolve("consul-apply-prod.png"))
            pressButton("Apply")
          }
          waitFor("The project has the production file", 30.seconds) { api.resolve("appsettings.json").readText() == "{\"environment\": \"prod\"}" }
          assertEquals(false, project.resolve("appsettings.json").exists())
        }
      }
    }
  }
}
