package dev.restudio.data.ui

import com.intellij.driver.sdk.ui.components.common.codeEditor
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.components.elements.popupMenu
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/** The schema actions of the tree: New Table and Show DDL. */
class SchemaUiTest {
  @Test
  fun newTableAndShowDdl() {
    val project = UiTestIde.newProject("schema")
    val db = ShopDatabase(project)
    val shop = SeedConnection("ui-shop", "shop", "SQLITE", file = db.file.toString())
    UiTestIde.run("newTableAndShowDdl", project, listOf(shop)) {
      val tree = openDatabases()
      tree.open("shop", "tables", "orders")

      tree.rightClickPath("shop", "tables", fullMatch = false)
      ui.popupMenu().select("New Table…")
      ui.dialog(title = "New Table in ", titleContains = true) {
        x("(//div[@class='JBTextField'])[1]").enterTextOnly("customers")
        action("Add").click()
        okButton.click()
      }
      waitFor("The file has the new table", 30.seconds) { "customers" in db.tables() }
      tree.open("shop", "tables", "customers")

      tree.rightClickPath("shop", "tables", "orders", fullMatch = false)
      ui.popupMenu().select("Show DDL")
      val ddl = ui.codeEditor("//div[@class='EditorsSplitters']//div[@class='EditorComponentImpl']")
      waitFor("The DDL editor shows the table", 30.seconds) { "CREATE TABLE" in ddl.text.uppercase() && "orders" in ddl.text }
    }
  }
}
