package dev.restudio.data.ui

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.ui.Finder
import com.intellij.driver.sdk.ui.components.UiComponent
import com.intellij.driver.sdk.ui.components.elements.JTreeUiComponent
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.awt.event.KeyEvent
import kotlin.time.Duration.Companion.seconds

/** The ways to find a row in the "Databases" tree: the "Select Opened Object" button and the speed search. */
class TreeNavigationUiTest {
  @Test
  fun buttonSelectsTableAndColumn() {
    val project = UiTestIde.newProject("locate")
    val db = ShopDatabase(project)
    val shop = SeedConnection("ui-shop", "shop", "SQLITE", file = db.file.toString())
    UiTestIde.run("buttonSelectsTableAndColumn", project, listOf(shop)) {
      val tree = openDatabases()
      tree.open("shop", "tables", "orders")
      tree.doubleClickPath("shop", "tables", "orders", fullMatch = false)
      val table = ui.editorTable()
      waitRows(table, 3)

      // The refresh of a closed connection drops its rows, so the button loads them again.
      tree.unload("shop")
      selectOpened()
      tree.waitSelected("shop", "tables", "orders")

      tree.unload("shop")
      table.clickCell(1, 2)
      selectOpened()
      tree.waitSelected("shop", "tables", "orders", "columns", "total")
      // A primary key column has another kind of row.
      table.clickCell(0, 0)
      selectOpened()
      tree.waitSelected("shop", "tables", "orders", "columns", "id")
      ScreenReference.paint(tree, UiTestIde.screenshotDir.resolve("tree-locate.png"))
    }
  }

  @Test
  fun speedSearchGoesThroughMatches() {
    val project = UiTestIde.newProject("speed-search")
    val db = ShopDatabase(project)
    listOf("customers", "order_items", "order_notes").forEach { db.execute("CREATE TABLE $it (id INTEGER)") }
    val shop = SeedConnection("ui-shop", "shop", "SQLITE", file = db.file.toString())
    UiTestIde.run("speedSearchGoesThroughMatches", project, listOf(shop)) {
      val tree = openDatabases()
      tree.open("shop", "tables", "orders")
      tree.clickPath("shop", "tables", "customers", fullMatch = false)
      "order".forEach { tree.key(KeyEvent.KEY_TYPED, KeyEvent.VK_UNDEFINED, it) }
      tree.waitSelected("shop", "tables", "order_items")
      ScreenReference.paint(tree, UiTestIde.screenshotDir.resolve("tree-speed-search.png"))
      for (name in listOf("order_notes", "orders")) {
        tree.key(KeyEvent.KEY_PRESSED, KeyEvent.VK_DOWN)
        tree.waitSelected("shop", "tables", name)
      }
      tree.key(KeyEvent.KEY_PRESSED, KeyEvent.VK_UP)
      tree.waitSelected("shop", "tables", "order_notes")
    }
  }

  @Test
  fun buttonSelectsRedisKey() {
    assumeTrue(UiTestIde.docker, "Docker is off")
    val name = "restudio-ui-redis-locate"
    val port = Docker.freePort()
    Docker.cleanup(name) {
      Docker.run("run", "-d", "--name", name, "-p", "127.0.0.1:$port:6379", "redis:7-alpine")
      Docker.waitForPort(port)
      Docker.retry { Docker.run("exec", name, "redis-cli", "HSET", "app:user:1", "a", "1") }
      // With keys in two databases, the tree shows the databases.
      Docker.run("exec", name, "redis-cli", "-n", "3", "HSET", "app:user:1", "a", "1", "b", "2")
      val redis = SeedConnection("ui-redis", "cache", "REDIS", host = "127.0.0.1", port = port)
      UiTestIde.run("buttonSelectsRedisKey", UiTestIde.newProject("redis-locate"), listOf(redis)) {
        val tree = openDatabases()
        for ((database, rows) in listOf("db3" to 2, "db0" to 1)) {
          tree.open("cache", database, "app", "user", "1")
          tree.doubleClickPath("cache", database, "app", "user", "1", fullMatch = false)
          waitRows(ui.editorTable(), rows)
          tree.unload("cache")
          selectOpened()
          tree.waitSelected("cache", database, "app", "user", "1")
          tree.unload("cache")
        }
      }
    }
  }

  @Test
  fun buttonSelectsMongoCollection() {
    assumeTrue(UiTestIde.docker, "Docker is off")
    val name = "restudio-ui-mongo-locate"
    val port = Docker.freePort()
    Docker.cleanup(name) {
      Docker.run("run", "-d", "--name", name, "-p", "127.0.0.1:$port:27017", "mongo:7")
      Docker.retry { Docker.run("exec", name, "mongosh", "--quiet", "shop", "--eval", "db.users.replaceOne({_id: 1}, {name: 'ada'}, {upsert: true})") }
      val mongo = SeedConnection("ui-mongo", "docs", "MONGODB", host = "127.0.0.1", port = port)
      UiTestIde.run("buttonSelectsMongoCollection", UiTestIde.newProject("mongo-locate"), listOf(mongo)) {
        val tree = openDatabases()
        tree.open("docs", "shop", "users")
        tree.doubleClickPath("docs", "shop", "users", fullMatch = false)
        waitRows(ui.editorTable(), 1)
        tree.unload("docs")
        selectOpened()
        tree.waitSelected("docs", "shop", "users")
      }
    }
  }

  /** A button above the tree. The data editor has a "Refresh" button too. */
  private fun Finder.treeAction(text: String): UiComponent =
    x("//div[@class='DataExplorer']//div[@class='ActionButton' and @accessiblename='$text']")

  private fun Driver.selectOpened() = run("Select Opened Object")

  /**
   * Runs the button [text] above the tree. An IDE in the background does not update its toolbars, so the test updates the
   * toolbar until the button is on.
   */
  private fun Driver.run(text: String) {
    val toolbar = ui.x("//div[@class='DataExplorer']//div[@class='ActionToolbarImpl']")
    val button = ui.treeAction(text)
    waitFor("The button '$text' is on", 30.seconds) {
      withContext(OnDispatcher.EDT) { cast(toolbar.component, SwingToolbar::class).updateActionsImmediately() }
      button.isEnabled()
    }
    withContext(OnDispatcher.EDT) { cast(button.component, SwingActionButton::class).click() }
  }

  /** Closes the connection row [name] and drops the rows below it. */
  private fun JTreeUiComponent.unload(name: String) {
    clickPath(name, fullMatch = false)
    driver.run("Refresh")
    waitFor("The refresh of $name ends", 30.seconds) { collectExpandedPathsAsStrings().none { "Loading" in it } }
    collapsePath(name, fullMatch = false)
  }

  /**
   * Waits until the row of [path] is the only selected row. The tree shows a mark before and details after a name, and the
   * speed search splits a name at the match.
   */
  private fun JTreeUiComponent.waitSelected(vararg path: String) {
    waitFor("The tree selects ${path.joinToString(" / ")}", 30.seconds, getter = { collectSelectedPaths().map { it.path.takeLast(path.size) } }, checker = { selected ->
      val parts = selected.singleOrNull()
      parts != null && parts.size == path.size && parts.zip(path).all { (part, name) -> name in part.split(' ') || part.replace(" ", "") == name }
    })
  }

  /** Gives a key event to the key listeners of the tree. The IDE window can be in the background, so the test has no keyboard. */
  private fun JTreeUiComponent.key(id: Int, code: Int, char: Char = KeyEvent.CHAR_UNDEFINED) {
    val ide: Driver = driver
    ide.withContext(OnDispatcher.EDT) {
      val event = ide.new(RemoteKeyEvent::class, component, id, System.currentTimeMillis(), 0, code, char)
      for (listener in ide.cast(component, KeyTarget::class).getKeyListeners()) {
        if (id == KeyEvent.KEY_TYPED) listener.keyTyped(event) else listener.keyPressed(event)
      }
    }
  }
}

@Remote("com.intellij.openapi.actionSystem.ActionToolbar")
interface SwingToolbar {
  fun updateActionsImmediately()
}

@Remote("java.awt.event.KeyEvent")
interface RemoteKeyEvent

@Remote("java.awt.event.KeyListener")
interface RemoteKeyListener {
  fun keyTyped(event: RemoteKeyEvent)
  fun keyPressed(event: RemoteKeyEvent)
}

@Remote("java.awt.Component")
interface KeyTarget {
  fun getKeyListeners(): Array<RemoteKeyListener>
}
