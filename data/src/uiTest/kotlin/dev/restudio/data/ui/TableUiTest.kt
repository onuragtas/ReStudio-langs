package dev.restudio.data.ui

import com.intellij.driver.sdk.ui.components.common.ideFrame
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.components.elements.textComponent
import com.intellij.driver.sdk.ui.components.elements.comboBox
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/** The tree, the connection dialog and the table data editor against a SQLite file. */
class TableUiTest {
  @Test
  fun addConnectionThroughDialog() {
    val project = UiTestIde.newProject("connection")
    val db = ShopDatabase(project)
    UiTestIde.run("addConnectionThroughDialog", project) {
      val tree = openDatabases()
      ideFrame { action("New Connection…").click() }
      ui.dialog(title = "New Connection") {
        textComponent("//div[@class='JBTextField' and @accessiblename='Name:']").text = "shop"
        comboBox("//div[@class='ComboBox' and @accessiblename='Type:']").selectItem("SQLite")
        textComponent("//div[@class='ExtendableTextField' and @accessiblename='File:']").text = db.file.toString()
        okButton.click()
      }
      tree.open("shop", "tables", "orders")
    }
  }

  @Test
  fun tableEditorFiltersAndAddsRow() {
    val project = UiTestIde.newProject("table")
    val db = ShopDatabase(project)
    val shop = SeedConnection("ui-shop", "shop", "SQLITE", file = db.file.toString())
    UiTestIde.run("tableEditorFiltersAndAddsRow", project, listOf(shop)) {
      val tree = openDatabases()
      tree.open("shop", "tables", "orders")
      tree.doubleClickPath("shop", "tables", "orders", fullMatch = false)
      val table = ui.editorTable()
      waitRows(table, 3)
      val where = ui.whereField()
      where.enterText("total > 15")
      waitRows(table, 2)
      where.enterText("")
      waitRows(table, 3)
      ideFrame { action("Add Row").click() }
      waitRows(table, 4)
      ideFrame { action("Submit Changes").click() }
      waitFor("The new row is in the file", 30.seconds) { db.count() == 4 }
      waitRows(table, 4)
    }
    assertEquals(4, db.count())
  }
}
