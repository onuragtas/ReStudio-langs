package dev.restudio.data.ui

import com.intellij.driver.sdk.openToolWindow
import com.intellij.driver.sdk.ui.components.elements.tree
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/** The filter box above the "Databases" tree, the folders of a table, and the "Query Log" tool window. */
class FilterAndLogUiTest {
  @Test
  fun filterBoxAndQueryLog() {
    val project = UiTestIde.newProject("filter-log")
    val db = ShopDatabase(project)
    db.execute("CREATE TABLE customers (id INTEGER PRIMARY KEY, email TEXT UNIQUE)")
    db.execute("CREATE TABLE order_items (id INTEGER PRIMARY KEY, order_id INTEGER REFERENCES orders(id))")
    db.execute("CREATE INDEX items_order ON order_items (order_id)")
    val shop = SeedConnection("ui-shop", "shop", "SQLITE", file = db.file.toString())
    UiTestIde.run("filterBoxAndQueryLog", project, listOf(shop)) {
      val tree = openDatabases()
      tree.open("shop", "tables", "order_items", "columns", "order_id")
      tree.open("shop", "tables", "order_items", "indexes", "items_order")
      tree.open("shop", "tables", "order_items", "foreign keys")
      ScreenReference.paint(tree, UiTestIde.screenshotDir.resolve("tree-folders.png"))

      // The filter keeps the found tables and the rows above them. Without the text, the tree opens its rows again.
      val filter = ui.x("//div[@class='DataExplorer']//div[@class='TextFieldWithProcessing']")
      fun shows(vararg path: String) = tree.findExpandedPath(*path, fullMatch = false) != null
      filter.enterTextOnly("order")
      waitFor("The tree shows only the found tables", 30.seconds) { shows("shop", "tables", "order_items") && !shows("shop", "tables", "customers") }
      ScreenReference.paint(ui.x("//div[@class='DataExplorer']"), UiTestIde.screenshotDir.resolve("tree-filter.png"))
      filter.enterTextOnly("nothing-has-this-name")
      waitFor("The tree has no table", 30.seconds) { !shows("shop") }
      filter.enterTextOnly("")
      waitFor("The tree shows the open rows again", 30.seconds) { shows("shop", "tables", "customers") && shows("shop", "tables", "order_items", "columns", "order_id") }

      tree.doubleClickPath("shop", "tables", "customers", fullMatch = false)
      waitRows(ui.editorTable(), 0)
      openToolWindow("Query Log")
      val log = ui.tree("//div[@class='QueryLogPanel']//div[@class='Tree']")
      waitFor("The log has the table", 30.seconds) { log.findExpandedPath("shop", "customers", fullMatch = false) != null }
      log.clickPath("shop", "customers", fullMatch = false)
      Thread.sleep(2000)
      ScreenReference.paint(ui.x("//div[@class='QueryLogPanel']"), UiTestIde.screenshotDir.resolve("query-log.png"))
      ScreenReference.paint(ui.x("//div[@class='IdeFrameImpl']//div[@class='IdeRootPane']"), UiTestIde.screenshotDir.resolve("ide-window.png"))
    }
  }

  /** The search index does not have a new key, so the filter must ask the server. */
  @Test
  fun filterFindsNewRedisKey() {
    assumeTrue(UiTestIde.docker, "Docker is off")
    val name = "restudio-ui-redis-filter"
    val port = Docker.freePort()
    Docker.cleanup(name) {
      Docker.run("run", "-d", "--name", name, "-p", "127.0.0.1:$port:6379", "redis:7-alpine")
      Docker.retry { Docker.run("exec", name, "redis-cli", "MSET", "app:user:1", "a", "app:order:7", "b").also { check("OK" in it) } }
      val redis = SeedConnection("ui-redis", "cache", "REDIS", host = "127.0.0.1", port = port)
      UiTestIde.run("filterFindsNewRedisKey", UiTestIde.newProject("redis-filter"), listOf(redis)) {
        val tree = openDatabases()
        tree.open("cache", "app", "user")
        Docker.run("exec", name, "redis-cli", "SET", "app:invoice:42", "c")
        ui.x("//div[@class='DataExplorer']//div[@class='TextFieldWithProcessing']").enterTextOnly("invoice")
        waitFor("The tree shows only the new key", 30.seconds) {
          tree.findExpandedPath("cache", "app", "invoice", fullMatch = false) != null && tree.findExpandedPath("cache", "app", "user", fullMatch = false) == null
        }
        ScreenReference.paint(ui.x("//div[@class='DataExplorer']"), UiTestIde.screenshotDir.resolve("tree-filter-redis.png"))
      }
    }
  }
}
