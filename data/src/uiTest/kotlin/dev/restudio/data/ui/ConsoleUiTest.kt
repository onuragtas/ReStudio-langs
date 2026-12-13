package dev.restudio.data.ui

import com.intellij.driver.sdk.ui.components.common.codeEditor
import com.intellij.driver.sdk.ui.components.common.ideFrame
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/** The SQL console: run, result tabs, pin and the value panel. */
class ConsoleUiTest {
  @Test
  fun consoleRunsQueriesIntoTabs() {
    val project = UiTestIde.newProject("console")
    val db = ShopDatabase(project)
    val shop = SeedConnection("ui-shop", "shop", "SQLITE", file = db.file.toString())
    UiTestIde.run("consoleRunsQueriesIntoTabs", project, listOf(shop)) {
      val tree = openDatabases()
      tree.open("shop")
      val consoleXpath = "//div[@class='EditorsSplitters']//div[@class='EditorComponentImpl']"
      // The tree can drop the first click while it loads, and the toolbar updates after the selection. So each try selects the row again.
      waitFor("The console opens", 60.seconds) {
        if (ui.xx(consoleXpath).list().isEmpty()) {
          tree.clickPath("shop", fullMatch = false)
          ideFrame { action("Open Console").click() }
        }
        ui.xx(consoleXpath).list().isNotEmpty()
      }
      val editor = ui.codeEditor(consoleXpath)
      editor.text = "SELECT customer, total FROM orders ORDER BY id"
      editor.moveCaretToOffset(0)
      ideFrame { action("Run Statement").click() }
      val tabs = ui.x("//div[@class='EditorsSplitters']//div[@class='JBTabbedPane']")
      waitRows(ui.dataTable("//div[@class='EditorsSplitters']//div[@class='JBTabbedPane']//div[@class='JBTable']"), 3)
      check(tabs.tabCount() == 1) { "One result tab is expected" }

      ideFrame { toggleOn("Pin Result Tab") }
      editor.text = "SELECT customer FROM orders WHERE total > 15"
      editor.moveCaretToOffset(0)
      ideFrame { action("Run Statement").click() }
      waitFor("A second result tab opens", 30.seconds) { tabs.tabCount() == 2 }
      val second = ui.dataTable("//div[@class='EditorsSplitters']//div[@class='JBTabbedPane']//div[@class='JBTable']")
      waitRows(second, 2)

      ideFrame { toggleOn("Value Panel") }
      second.clickCell(0, 0)
      val viewer = ui.x("//div[@class='EditorsSplitters']//div[@class='ValueViewer']")
      waitFor("The value panel shows the cell", 30.seconds) {
        viewer.hasSubtext("bob") ||
        viewer.xx("//div[@class='EditorComponentImpl']").list().any { it.getAllTexts().any { t -> "bob" in t.text } }
      }
    }
  }
}
