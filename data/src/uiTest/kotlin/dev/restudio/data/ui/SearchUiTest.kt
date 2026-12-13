package dev.restudio.data.ui

import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.ui.components.elements.list
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/** Search Everywhere: the "Database" tab finds a table and opens it. */
class SearchUiTest {
  @Test
  fun searchEverywhereOpensTable() {
    val project = UiTestIde.newProject("search")
    val db = ShopDatabase(project)
    val shop = SeedConnection("ui-shop", "shop", "SQLITE", file = db.file.toString())
    UiTestIde.run("searchEverywhereOpensTable", project, listOf(shop)) {
      val tree = openDatabases()
      // The connect builds the object list that the search reads.
      tree.open("shop", "tables", "orders")
      invokeAction("SearchEverywhere", now = false, component = tree.component)
      val popup = ui.x("//div[@class='SePopupContentPane']")
      popup.x("//div[@class='JLabel' and @visible_text='Database']").click()
      popup.x("//div[@class='SeTextField']").enterTextOnly("orders")
      val results = popup.list("//div[@class='SeResultJBList']")
      waitFor("The search finds the table", 30.seconds) { results.items.any { "orders" in it } }
      results.doubleClickItem(results.items.first { "orders" in it })
      waitRows(ui.editorTable(), 3)
    }
  }
}
