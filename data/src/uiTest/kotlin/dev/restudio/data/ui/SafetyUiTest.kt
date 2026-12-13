package dev.restudio.data.ui

import com.intellij.driver.sdk.ui.components.common.ideFrame
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/** A PROD connection: the editor shows the banner, and a write asks first. */
class SafetyUiTest {
  @Test
  fun prodConnectionShowsBannerAndConfirmsWrite() {
    val project = UiTestIde.newProject("prod")
    val db = ShopDatabase(project)
    val shop = SeedConnection("ui-prod", "shop", "SQLITE", file = db.file.toString(), connectionType = "PROD", confirmWrites = true)
    UiTestIde.run("prodConnectionShowsBannerAndConfirmsWrite", project, listOf(shop)) {
      val tree = openDatabases()
      tree.open("shop", "tables", "orders")
      tree.doubleClickPath("shop", "tables", "orders", fullMatch = false)
      val table = ui.editorTable()
      waitRows(table, 3)
      ui.x("//div[@class='EditorsSplitters']//div[@class='JBLabel' and @visible_text='PROD · shop']").shouldBeVisible()

      ideFrame { action("Add Row").click() }
      waitRows(table, 4)
      ideFrame { action("Submit Changes").click() }
      ui.dialog(title = "Protected Connection") { pressButton("No") }
      assertEquals(3, db.count(), "The answer No keeps the data")

      ideFrame { action("Submit Changes").click() }
      ui.dialog(title = "Protected Connection") { pressButton("Yes") }
      waitFor("The new row is in the file", 30.seconds) { db.count() == 4 }
    }
  }
}

private fun com.intellij.driver.sdk.ui.components.UiComponent.shouldBeVisible() {
  waitFor("The component is visible", 30.seconds) { present() }
}
