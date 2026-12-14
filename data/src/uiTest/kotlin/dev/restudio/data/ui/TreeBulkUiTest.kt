package dev.restudio.data.ui

import com.intellij.driver.client.Remote
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.ui.components.elements.JTreeUiComponent
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.components.elements.popupMenu
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/** The tree actions with more than one selected row. */
class TreeBulkUiTest {
  @Test
  fun dropsTablesAndRemovesConnections() {
    val project = UiTestIde.newProject("bulk")
    val db = ShopDatabase(project)
    db.execute("CREATE TABLE customers (id INTEGER PRIMARY KEY)")
    db.execute("CREATE TABLE logs (id INTEGER PRIMARY KEY)")
    // The location of each row has the name of the file, so the connections have other names than it.
    val connections = listOf("alpha", "beta", "gamma").map { SeedConnection("ui-$it", it, "SQLITE", file = db.file.toString()) }
    UiTestIde.run("dropsTablesAndRemovesConnections", project, connections) {
      val tree = openDatabases()
      tree.open("alpha", "tables", "orders")

      tree.selectRows("customers", "logs")
      // A right click on a selected row keeps the selection.
      tree.rightClickPath("alpha", "tables", "logs", fullMatch = false)
      ui.popupMenu().select("Drop…")
      ui.dialog(title = "Drop…") { pressButton("Yes") }
      waitFor("The file has only the orders", 30.seconds) { db.tables() == listOf("orders") }
      waitFor("The tree has only the orders", 30.seconds) { tree.rows().none { "logs" in it || "customers" in it } && tree.rows().any { "orders" in it } }

      tree.selectRows("beta", "gamma")
      tree.rightClickPath("beta", fullMatch = false)
      ui.popupMenu().select("Remove Connection")
      ui.dialog(title = "Remove Connection") { pressButton("Yes") }
      waitFor("The tree has one connection", 30.seconds) { tree.rows().none { "beta" in it || "gamma" in it } }
      assertEquals(true, tree.rows().any { "alpha" in it })
    }
  }

  @Test
  fun deletesRedisKeysAndGroups() {
    assumeTrue(UiTestIde.docker, "Docker is off")
    val name = "restudio-ui-redis-bulk"
    val port = Docker.freePort()
    Docker.cleanup(name) {
      Docker.run("run", "-d", "--name", name, "-p", "127.0.0.1:$port:6379", "redis:7-alpine")
      Docker.waitForPort(port)
      Docker.retry { Docker.run("exec", name, "redis-cli", "MSET", "cart:1", "a", "cart:2", "b", "single", "c", "keep", "d") }
      val redis = SeedConnection("ui-redis", "cache", "REDIS", host = "127.0.0.1", port = port)
      UiTestIde.run("deletesRedisKeysAndGroups", UiTestIde.newProject("redis-bulk"), listOf(redis)) {
        val tree = openDatabases()
        tree.open("cache", "single")
        tree.selectRows("cart", "single")
        tree.rightClickPath("cache", "single", fullMatch = false)
        ui.popupMenu().select("Delete Keys…")
        ui.dialog(title = "Delete Keys") { pressButton("Yes") }
        waitFor("Redis has only the key that was not selected", 30.seconds) { Docker.run("exec", name, "redis-cli", "KEYS", "*").trim() == "keep" }
      }
    }
  }

  private fun JTreeUiComponent.rows(): List<String> = collectExpandedPaths().map { it.path.last() }

  /** Selects the visible rows whose text has one of [names] as a word. */
  private fun JTreeUiComponent.selectRows(vararg names: String) {
    val rows = collectExpandedPaths().filter { row -> names.any { it in row.path.last().split(' ') } }.map { it.row }
    assertEquals(names.size, rows.size, "Each name has one row")
    val ide = driver
    ide.withContext(OnDispatcher.EDT) {
      val target = ide.cast(component, RowTarget::class)
      target.clearSelection()
      rows.forEach { target.addSelectionRow(it) }
    }
  }
}

@Remote("javax.swing.JTree")
interface RowTarget {
  fun clearSelection()
  fun addSelectionRow(row: Int)
}
