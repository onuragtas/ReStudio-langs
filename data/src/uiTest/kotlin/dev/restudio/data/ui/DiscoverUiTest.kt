package dev.restudio.data.ui

import com.intellij.driver.sdk.openFile
import com.intellij.driver.sdk.ui.components.elements.JTableUiComponent
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.seconds

/** The suggestions for the connections that the IDE finds in the project files. */
class DiscoverUiTest {
  @Test
  fun suggestAndImportConnections() {
    val project = UiTestIde.newProject("discover")
    project.resolve("config.php").writeText("""
      <?php
      if(!defined('MONGO_STATS_HOST')) define('MONGO_STATS_HOST','mongodb://mongo01.invalid:27017/?replicaSet=rs0');
      define('APP', 'shop');
    """.trimIndent() + "\n")
    // Two servers accept connections. The port of PostgreSQL is closed.
    val servers = List(2) { ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) }
    val closed = ServerSocket(0).use { it.localPort }
    project.resolve(".env").writeText("DB_CONNECTION=mysql\nDB_HOST=127.0.0.1\nDB_PORT=${servers[0].localPort}\nDB_DATABASE=shop\nDB_USERNAME=app\nDB_PASSWORD=ui-secret\nREDIS_URL=redis://127.0.0.1:${servers[1].localPort}/1\n")
    project.resolve("production").createDirectories().resolve("main.go").writeText("package main\n\nvar dsn = \"postgres://app:ui-secret@127.0.0.1:$closed/crm\"\n")
    UiTestIde.run("suggestAndImportConnections", project) {
      val tree = openDatabases()
      ScreenReference.paint(ui.x("//div[@class='DataExplorer']"), UiTestIde.screenshotDir.resolve("discover-empty-tree.png"))
      openFile("config.php")
      val banners = "//div[@class='EditorNotificationPanel' and contains(@visible_text, 'is not in Databases') or @class='EditorNotificationPanel' and .//div[contains(@visible_text, 'is not in Databases')]]"
      waitFor("The bar suggests the MongoDB connection", 60.seconds) { ui.xx(banners).list().isNotEmpty() }
      Thread.sleep(1000)
      ScreenReference.paint(ui.x("//div[@class='IdeFrameImpl']//div[@class='IdeRootPane']"), UiTestIde.screenshotDir.resolve("discover-banner.png"))
      ui.x("$banners//div[@visible_text='Add to Databases…']").click()
      val dialog = ui.x("//div[@title='New Connection']")
      waitFor("The dialog opens", 30.seconds) { ui.xx("//div[@title='New Connection']").list().isNotEmpty() }
      Thread.sleep(1000)
      ScreenReference.paint(dialog.x("//div[@class='DialogRootPane']"), UiTestIde.screenshotDir.resolve("discover-dialog.png"))
      dialog.x("//div[@class='JButton' and @visible_text='OK']").click()
      waitFor("The tree has the connection", 30.seconds) { tree.findExpandedPath("discover", "MongoDB", fullMatch = false) != null }
      waitFor("The bar is gone", 30.seconds) { ui.xx(banners).list().isEmpty() }

      // The project scan does not show the saved connection again.
      val import = "//div[@title='Import Connections from Project']"
      waitFor("The list opens", 60.seconds, interval = 3.seconds) {
        if (ui.xx(import).list().isEmpty()) ui.action("Import from Project…").click()
        Thread.sleep(2000)
        ui.xx(import).list().isNotEmpty()
      }
      val table: JTableUiComponent = ui.dataTable("$import//div[@class='JBTable' or contains(@classhierarchy, 'JBTable')]")
      waitRows(table, 3)
      // The check takes the mark from the closed server.
      waitFor("The check of the servers ends", 30.seconds) {
        val rows = table.content().values.map { it.values.toList() }
        rows.count { "Reachable" in it } == 2 && rows.count { "Closed" in it } == 1
      }
      ScreenReference.paint(ui.x("$import//div[@class='DialogRootPane']"), UiTestIde.screenshotDir.resolve("discover-import.png"))
      ui.x("$import//div[@class='JButton' and @visible_text='Add']").click()
      waitFor("The tree has the connections with a server", 30.seconds) {
        listOf("MongoDB", "shop", "Redis").all { tree.findExpandedPath("discover", it, fullMatch = false) != null }
      }
      check(tree.findExpandedPath("discover", "crm", fullMatch = false) == null) { "The import added the closed server" }
      ScreenReference.paint(ui.x("//div[@class='IdeFrameImpl']//div[@class='IdeRootPane']"), UiTestIde.screenshotDir.resolve("discover-done.png"))
    }
    servers.forEach { it.close() }
  }
}
