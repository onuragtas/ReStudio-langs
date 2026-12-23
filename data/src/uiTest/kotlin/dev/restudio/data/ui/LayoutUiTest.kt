package dev.restudio.data.ui

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.ui.components.UiComponent
import com.intellij.driver.sdk.ui.components.elements.comboBox
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.remote.Window
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.awt.Rectangle
import kotlin.time.Duration.Companion.seconds

@Remote("com.intellij.ui.ScreenUtil")
interface Screens {
  fun getMainScreenBounds(): Rectangle
}

/** The layout of the main screens: the parts in an 800 px wide window, and the comparison with the reference pictures. */
class LayoutUiTest {
  @Test
  fun tableEditorLayout() {
    val project = UiTestIde.newProject("layout")
    val db = ShopDatabase(project, rows = 250)
    val shop = SeedConnection("ui-shop", "shop", "SQLITE", file = db.file.toString())
    UiTestIde.run("tableEditorLayout", project, listOf(shop)) {
      // The window is narrow before "Databases" opens. A side window keeps its width when the IDE window becomes smaller.
      resizeIde(800, 700)
      val tree = openDatabases()
      // The "Databases" tool window is on the right side, as in the JetBrains IDEs.
      val frame = ui.x("//div[@class='IdeFrameImpl']").screenBounds
      check(tree.screenBounds.x > frame.x + frame.width / 2) { "The Databases tree is not on the right: ${tree.screenBounds} in $frame" }
      tree.open("shop", "tables", "orders")
      tree.doubleClickPath("shop", "tables", "orders", fullMatch = false)
      waitRows(ui.editorTable(), 100)
      // A link hides when it has no page to show. On the second page, both links show.
      ui.inEditor("@class='ActionLink' and @accessiblename='›'").click()
      ui.label("101–200 of 250")

      // The "Databases" tool window stays open, so the editor has only a part of the 800 px.
      checkVisible(tableParts())
      val fields = listOf(ui.whereField(), ui.orderByField()).map { it.component.width }
      check(fields.all { it >= 60 }) { "The filter fields are too narrow: $fields" }

      hideDatabases()
      resizeIde(1200, 700)
      checkVisible(tableParts())
      ScreenReference.check("table-editor", ui.editors(), listOf(ui.label("Loaded in"), ui.editorTab("orders")))
    }
  }

  @Test
  fun connectionDialogLayout() {
    UiTestIde.run("connectionDialogLayout", UiTestIde.newProject("dialog-layout")) {
      openDatabases()
      resizeIde(800, 700)
      openConnectionDialog()
      ui.dialog(title = "New Connection") {
        val kind = comboBox("//div[@class='ComboBox' and @accessiblename='Type:']")
        for (name in listOf("MongoDB", "SQLite", "Redis", "PostgreSQL")) {
          kind.selectItem(name)
          checkVisible(dialogButtons())
        }
        // The default height depends on the screen, so the picture has a fixed size.
        resize(760, 800)
        ScreenReference.check("connection-dialog", x("//div[@class='DialogRootPane']"),
                              listOf(x("//div[@class='JBTextField' and @accessiblename='Name:']"), x("//div[@class='JButton' and @visible_text='OK']")))

        // The Environment section opens and closes. The window grows, and it stays on the screen.
        val screen = driver.utility(Screens::class).getMainScreenBounds()
        fun environment() = x("//div[@class='JBLabel' and contains(@accessiblename, 'Environment')]")
        fun readOnly() = xx("//div[@class='JBCheckBox' and contains(@accessiblename, 'Read-only')]").list()
        check(readOnly().isEmpty()) { "The Environment section is open in a new connection" }
        driver.withContext(OnDispatcher.EDT) { driver.cast(component, Window::class).setBounds(40, screen.y + screen.height - 700, 760, 700) }
        environment().click()
        waitFor("The Environment section is open", 15.seconds) { readOnly().isNotEmpty() }
        waitFor("The dialog is on the screen", 15.seconds, getter = { screenBounds }, checker = { it.height > 700 && screen.contains(it) })
        checkVisible(dialogButtons())
        ScreenReference.paint(x("//div[@class='DialogRootPane']"), UiTestIde.screenshotDir.resolve("connection-dialog-environment.png"))
        environment().click()
        waitFor("The Environment section is closed", 15.seconds) { readOnly().isEmpty() }

        // A low window cuts the form, and the buttons stay.
        resize(760, 350)
        checkVisible(dialogButtons())
        x("//div[@class='JButton' and @visible_text='Cancel']").click()
      }
    }
  }

  @Test
  fun redisKeyEditorLayout() {
    assumeTrue(UiTestIde.docker, "Docker is off")
    val name = "restudio-ui-redis-layout"
    val port = Docker.freePort()
    Docker.cleanup(name) {
      Docker.run("run", "-d", "--name", name, "-p", "127.0.0.1:$port:6379", "redis:7-alpine")
      Docker.waitForPort(port)
      // A long key name must not push the actions out of the header.
      val key = "app:production:customer:session:0123456789abcdef0123456789abcdef:details"
      Docker.retry { Docker.run("exec", name, "redis-cli", "HSET", key, "a", "1") }
      val redis = SeedConnection("ui-redis", "cache", "REDIS", host = "127.0.0.1", port = port)
      UiTestIde.run("redisKeyEditorLayout", UiTestIde.newProject("redis-layout"), listOf(redis)) {
        // The window is narrow before "Databases" opens. A side window keeps its width when the IDE window becomes smaller.
        resizeIde(800, 700)
        val tree = openDatabases()
        val path = arrayOf("cache", "app", "production", "customer", "session", "0123456789abcdef0123456789abcdef", "details")
        tree.open(*path)
        tree.doubleClickPath(*path, fullMatch = false)
        waitRows(ui.editorTable(), 1)

        checkVisible(redisActions())

        hideDatabases()
        resizeIde(1200, 700)
        checkVisible(redisActions())
        // The memory of a key depends on the Redis build.
        ScreenReference.check("redis-key-editor", ui.editors(), listOf(ui.x("//div[@class='EditorsSplitters']//div[@class='SimpleColoredComponent' and contains(@visible_text, 'Memory')]"), ui.editorTab("details")))
      }
    }
  }

  private fun Driver.tableParts(): Map<String, UiComponent> = mapOf(
    "WHERE" to ui.whereField(),
    "ORDER BY" to ui.orderByField(),
    "previous page" to ui.inEditor("@class='ActionLink' and @accessiblename='‹'"),
    "next page" to ui.inEditor("@class='ActionLink' and @accessiblename='›'"),
    "rows" to ui.label("101–200 of 250"),
    "page size" to ui.inEditor("@class='ComboBox'"),
    "search" to ui.inEditor("@class='SearchTextField'"),
    "refresh" to ui.inEditor("@class='ActionButton' and @accessiblename='Refresh'"),
    "submit" to ui.inEditor("@class='ActionButton' and @accessiblename='Submit Changes'"),
  )

  private fun Driver.redisActions(): Map<String, UiComponent> =
    listOf("Refresh", "Add Item…", "Delete Items", "Rename Key…", "Set TTL…", "Open in Console", "Delete Key").associateWith { text ->
      ui.inEditor("@class='ActionButton' and @accessiblename='$text'")
    }

  private fun UiComponent.resize(width: Int, height: Int) = driver.withContext(OnDispatcher.EDT) {
    driver.cast(component, Window::class).setBounds(40, 40, width, height)
  }

  private fun UiComponent.dialogButtons(): Map<String, UiComponent> =
    listOf("Test Connection", "Cancel", "OK").associateWith { x("//div[@class='JButton' and @visible_text='$it']") }
}
