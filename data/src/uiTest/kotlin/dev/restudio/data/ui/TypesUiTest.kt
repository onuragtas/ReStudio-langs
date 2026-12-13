package dev.restudio.data.ui

import com.intellij.driver.sdk.ui.components.common.ideFrame
import com.intellij.driver.sdk.ui.components.elements.JTableUiComponent
import com.intellij.driver.sdk.ui.components.elements.comboBox
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.awt.Point
import kotlin.time.Duration.Companion.seconds

/** The cell editors by type: the list of a boolean, the calendar of a date, and the check of a number before the submit. */
class TypesUiTest {
  @Test
  fun typedCellEditorsCheckAndWrite() {
    val project = UiTestIde.newProject("types")
    val db = ShopDatabase(project)
    db.execute("CREATE TABLE typed (id INTEGER PRIMARY KEY, active BOOLEAN, day DATE, price DECIMAL(5,2))")
    db.execute("INSERT INTO typed VALUES (1, 0, '2026-03-04', 10)")
    val shop = SeedConnection("ui-shop", "shop", "SQLITE", file = db.file.toString())
    UiTestIde.run("typedCellEditorsCheckAndWrite", project, listOf(shop)) {
      val tree = openDatabases()
      tree.open("shop", "tables", "typed")
      tree.doubleClickPath("shop", "tables", "typed", fullMatch = false)
      val table = ui.editorTable()
      waitRows(table, 1)

      val list = "//div[@class='EditorsSplitters']//div[@class='JBTable']//div[@class='ComboBox']"
      edit(table, 1, list)
      ui.comboBox(list).selectItem("true")
      waitFor("The cell has the new value", 15.seconds) { table.getValueAt(0, 1) == "1" }

      val field = "//div[@class='EditorsSplitters']//div[@class='JBTable']//div[@class='ExtendableTextField']"
      edit(table, 2, field)
      val date = ui.x(field)
      date.click(Point(date.component.width - 14, date.component.height / 2))
      ui.x("//div[@class='DateTimePanel']//div[@class='JButton' and @accessiblename='2026-03-25']").click()
      waitFor("The cell has the new date", 15.seconds) { table.getValueAt(0, 2) == "2026-03-25" }

      edit(table, 3, field)
      ui.x(field).enterText("12,5")
      ideFrame { action("Submit Changes").click() }
      ui.dialog(title = "Values That Do Not Fit") { okButton.click() }
      assertEquals("0", db.value("SELECT active FROM typed"))
      edit(table, 3, field)
      ui.x(field).enterText("12.5")
      ideFrame { action("Submit Changes").click() }
      waitFor("The new values are in the file", 30.seconds) {
        db.value("SELECT active || ' ' || day || ' ' || price FROM typed") == "1 2026-03-25 12.5"
      }
    }
  }

  /** Starts the editor of a cell. A click can get lost while the table loads, so this tries again. */
  private fun com.intellij.driver.client.Driver.edit(table: JTableUiComponent, column: Int, editor: String) {
    waitFor("The cell editor opens", 30.seconds, interval = 1.seconds) {
      if (ui.xx(editor).list().isEmpty()) table.doubleClickCell(0, column)
      ui.xx(editor).list().isNotEmpty()
    }
  }
}
