package dev.restudio.data.ui

import com.intellij.driver.sdk.ui.components.elements.comboBox
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.components.elements.popupMenu
import com.intellij.driver.sdk.ui.components.elements.tree
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/** The map of the shown rows, and the network and login settings of a connection. */
class MapUiTest {
  @Test
  fun showsRowsOnTheMap() {
    val project = UiTestIde.newProject("map")
    val db = ShopDatabase(project)
    db.execute("CREATE TABLE shops (id INTEGER PRIMARY KEY, name TEXT, lat REAL, lon REAL, area TEXT)")
    db.execute("INSERT INTO shops (name, lat, lon, area) VALUES ('Istanbul', 41.0, 29.0, 'POLYGON((28 40.5,30 40.5,30 41.5,28 41.5,28 40.5))'), " +
               "('Berlin', 52.5, 13.4, 'LINESTRING(13 52,14 53)'), ('Cairo', 30.0, 31.2, 'broken')")
    val seed = SeedConnection("ui-map", "shop", "SQLITE", file = db.file.toString())
    UiTestIde.run("showsRowsOnTheMap", project, listOf(seed)) {
      val tree = openDatabases()
      tree.open("shop", "tables", "shops")
      tree.doubleClickPath("shop", "tables", "shops", fullMatch = false)
      val table = ui.editorTable()
      waitRows(table, 3)
      table.rightClickCell(0, 4)
      ui.popupMenu().select("Tools", "Map…")
      ui.dialog(title = "Map of the Shown Rows") {
        fun shows(text: String) = waitFor("The map shows: $text", 20.seconds) { xx("//div[contains(@visible_text, '$text')]").list().isNotEmpty() }
        shows("2 places")
        shows("1 row has")
        ScreenReference.paint(x("//div[@class='DialogRootPane']"), UiTestIde.screenshotDir.resolve("map-area.png"))
        comboBox("//div[@class='ComboBox' and @accessiblename='Place:']").selectItem("lat, lon")
        shows("3 places")
        val map = x("//div[@class='MapPanel']")
        // The map shows all places, so the place in the middle is not a shop.
        map.click()
        shows("3 places")
        ScreenReference.paint(x("//div[@class='DialogRootPane']"), UiTestIde.screenshotDir.resolve("map-points.png"))
        pressButton("OK")
      }
    }
  }

  @Test
  fun setsTheNetworkAndTheLogin() {
    UiTestIde.run("setsTheNetworkAndTheLogin", UiTestIde.newProject("network")) {
      openDatabases()
      resizeIde(1000, 900)
      openConnectionDialog()
      ui.dialog(title = "New Connection") {
        fun shows(text: String) = waitFor("The dialog shows: $text", 20.seconds) { xx("//div[contains(@visible_text, '$text') or contains(@accessiblename, '$text')]").list().isNotEmpty() }
        fun hides(text: String) = waitFor("The dialog hides: $text", 20.seconds) { xx("//div[contains(@visible_text, '$text') or contains(@accessiblename, '$text')]").list().isEmpty() }
        fun paint(name: String) = ScreenReference.paint(x("//div[@class='DialogRootPane']"), UiTestIde.screenshotDir.resolve("$name.png"))
        val login = comboBox("//div[@class='ComboBox' and @accessiblename='Login with:']")
        login.selectItem("HashiCorp Vault")
        shows("Secret path:")
        hides("AWS profile:")
        paint("login-vault")
        login.selectItem("AWS IAM (RDS)")
        shows("AWS profile:")
        hides("Secret path:")
        // Kafka has no IAM login here, so the dialog goes back to the password.
        comboBox("//div[@class='ComboBox' and @accessiblename='Type:']").selectItem("Kafka")
        hides("AWS profile:")
        waitFor("The login is a password", 10.seconds) { login.getSelectedItem() == "Password" }
        comboBox("//div[@class='ComboBox' and @accessiblename='Type:']").selectItem("PostgreSQL")
        x("//div[@class='JBLabel' and contains(@accessiblename, 'Proxy and Cloud Tunnel')]").click()
        val route = comboBox("//div[@class='ComboBox' and @accessiblename='Connect through:']")
        route.selectItem("SOCKS 5 proxy")
        shows("Optional.")
        paint("network-proxy")
        x("//div[@class='JBTextField' and @accessiblename='Name:']").enterText("shop")
        pressButton("OK")
        shows("Type the host of the proxy")
        route.selectItem("Kubernetes port forward")
        shows("Service or pod:")
        paint("network-kubernetes")
        route.selectItem("AWS Session Manager")
        shows("Instance:")
        shows("AWS profile:")
        paint("network-ssm")
        x("//div[@class='JButton' and @visible_text='Cancel']").click()
      }
    }
  }
}
