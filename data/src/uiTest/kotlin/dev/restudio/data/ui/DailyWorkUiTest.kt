package dev.restudio.data.ui

import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.openFile
import com.intellij.driver.sdk.ui.components.common.codeEditor
import com.intellij.driver.sdk.ui.components.elements.comboBox
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.components.elements.popupMenu
import com.intellij.driver.sdk.ui.components.elements.tree
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.seconds

/** The parts of the data plugin that a user needs each day: change rows, run a file, see the diagram, the server and the AI settings. */
class DailyWorkUiTest {
  @Test
  fun changesRowsInTheTable() {
    val project = UiTestIde.newProject("rows")
    val db = ShopDatabase(project)
    UiTestIde.run("changesRowsInTheTable", project, listOf(db.connection())) {
      val tree = openDatabases()
      // A new project has the "Databases" tool window on the right, as in the JetBrains IDEs.
      val editors = ui.editors().screenBounds
      check(tree.screenBounds.x > editors.x) { "The Databases tool window is not on the right: ${tree.screenBounds}, $editors" }

      tree.open("shop", "tables", "orders")
      tree.doubleClickPath("shop", "tables", "orders", fullMatch = false)
      val table = ui.editorTable()
      waitRows(table, 3)

      // A change shows in the cell, and only the submit writes it.
      fun edit(row: Int, column: Int, value: String) {
        val field = "//div[@class='EditorsSplitters']//div[@class='JBTable']//div[@class='ExtendableTextField']"
        waitFor("The cell editor opens", 30.seconds, interval = 1.seconds) {
          if (ui.xx(field).list().isEmpty()) table.doubleClickCell(row, column)
          ui.xx(field).list().isNotEmpty()
        }
        ui.x(field).enterText(value)
        waitFor("The cell shows $value", 15.seconds) { table.getValueAt(row, column) == value }
      }
      edit(0, 1, "eva")
      assertEquals("ada", db.value("SELECT customer FROM orders WHERE id = 1"))
      submitUntil("The change is in the file") { db.value("SELECT customer FROM orders WHERE id = 1") == "eva" }

      edit(1, 1, "nobody")
      clickUntil("Revert Changes", "The old value is back") { table.getValueAt(1, 1) == "bob" }

      table.rightClickCell(1, 0)
      ui.popupMenu().select("Clone Row")
      waitRows(table, 4)
      submitUntil("The file has the copy") { db.count("customer = 'bob' AND total = 20") == 2 }
      waitRows(table, 4)

      table.clickCell(2, 0)
      ui.action("Delete Rows").click()
      submitUntil("The row is not in the file") { db.count("customer = 'cem'") == 0 }
      waitRows(table, 3)
    }
  }

  @Test
  fun runsAFileAndShowsTheDiagram() {
    val project = UiTestIde.newProject("sql-file")
    val db = ShopDatabase(project)
    db.execute("CREATE TABLE order_items (id INTEGER PRIMARY KEY, order_id INTEGER REFERENCES orders(id))")
    project.resolve("fill.sql").writeText("INSERT INTO orders (customer, total) VALUES ('file 1', 1);\nINSERT INTO orders (customer, total) VALUES ('file 2', 2);\n")
    UiTestIde.run("runsAFileAndShowsTheDiagram", project, listOf(db.connection())) {
      val tree = openDatabases()
      tree.open("shop", "tables", "order_items")

      tree.rightClickPath("shop", "tables", fullMatch = false)
      ui.popupMenu().select("ER Diagram")
      waitFor("The diagram has the tables", 30.seconds) { ui.label("2 tables, 1 foreign keys").present() }
      ScreenReference.paint(ui.editors(), UiTestIde.screenshotDir.resolve("er-diagram.png"))

      openFile("fill.sql")
      val editor = ui.codeEditor("//div[@class='EditorsSplitters']//div[@class='EditorComponentImpl']")
      waitFor("The file is open", 30.seconds) { "file 1" in editor.text }
      invokeAction("ReStudio.Data.RunSqlFile", now = false, component = editor.component)
      val list = ui.x("//div[@class='HeavyWeightWindow']//div[@class='MyList' or @class='JBList']")
      waitFor("The list has the connection", 30.seconds) { list.present() && list.getAllTexts().any { "shop" in it.text } }
      list.getAllTexts().first { "shop" in it.text }.click()
      waitFor("The script wrote two rows", 60.seconds) { db.count("customer LIKE 'file %'") == 2 }
    }
  }

  @Test
  fun settingsOfConnectionsAndAi() {
    val project = UiTestIde.newProject("settings")
    UiTestIde.run("settingsOfConnectionsAndAi", project) {
      openDatabases()
      openConnectionDialog()
      ui.dialog(title = "New Connection") {
        comboBox("//div[@class='ComboBox' and @accessiblename='Type:']").selectItem("PostgreSQL")
        // The URL field is as wide as the host field or wider, and nothing covers it.
        val url = x("//div[@accessiblename='URL:' and contains(@class, 'TextField')]")
        val host = x("//div[@accessiblename='Host:' and contains(@class, 'TextField')]")
        checkVisible(mapOf("URL" to url, "Host" to host, "OK" to okButton))
        check(url.component.width >= host.component.width) { "The URL field is narrow: ${url.component.width}, ${host.component.width}" }
        x("//div[@class='JBLabel' and contains(@accessiblename, 'Environment')]").click()
        val access = comboBox("//div[@class='ComboBox' and @accessiblename='AI access:']")
        waitFor("The AI sees the schema and sample rows", 15.seconds, getter = { access.getSelectedItem() }) { it == "Default (schema and sample rows)" }
        x("//div[@class='JButton' and @visible_text='Cancel']").click()
      }

      invokeAction("ShowSettings", now = false)
      val settings = "//div[@class='MyDialog' or @class='FloatDialog']"
      val pages = ui.tree("$settings//div[@class='MyTree']")
      waitFor("The settings open", 60.seconds) { pages.present() }
      // The core plugin defines the group ReStudio, and this IDE has only the data plugin. Then the page is in Tools.
      // WorkspaceUiTest looks in the group.
      pages.expandPath("Tools", fullMatch = true)
      pages.clickRow { "Data AI" in it }
      val server = "$settings//div[@class='JBCheckBox' and @visible_text='Start the MCP server']"
      waitFor("The AI page opens", 60.seconds) { ui.xx(server).list().isNotEmpty() }
      ScreenReference.paint(ui.x("$settings//div[@class='JRootPane' or @class='DialogRootPane']"), UiTestIde.screenshotDir.resolve("ai-settings.png"))
      ui.x(server).click()
      val apply = ui.x("$settings//div[@class='JButton' and @visible_text='Apply']")
      waitFor("The button Apply is on", 30.seconds) { apply.component.isEnabled() }
      apply.click()
      waitFor("The MCP server runs", 60.seconds) { ui.xx("$settings//div[contains(@visible_text, 'The MCP server runs at')]").list().isNotEmpty() }
      ui.x(server).click()
      ui.x("$settings//div[@class='JButton' and @visible_text='OK']").click()
    }
  }

  @Test
  fun serverEditorShowsSessionsAndHealth() {
    assumeTrue(UiTestIde.docker, "Docker is off")
    val name = "restudio-ui-server"
    val port = Docker.freePort()
    Docker.cleanup(name) {
      Docker.run("run", "-d", "--name", name, "-p", "127.0.0.1:$port:5432", "-e", "POSTGRES_HOST_AUTH_METHOD=trust", "postgres:17")
      fun sql(text: String) = Docker.run("exec", name, "psql", "-h", "127.0.0.1", "-U", "postgres", "-tAc", text).trim()
      Docker.retry { sql("CREATE TABLE IF NOT EXISTS stock (id INT PRIMARY KEY)") }
      Docker.run("exec", "-d", name, "psql", "-h", "127.0.0.1", "-U", "postgres", "-c", "SELECT pg_sleep(1200)")
      val pg = SeedConnection("ui-pg", "pg", "POSTGRESQL", host = "127.0.0.1", port = port, user = "postgres", database = "postgres")
      UiTestIde.run("serverEditorShowsSessionsAndHealth", UiTestIde.newProject("server"), listOf(pg)) {
        val tree = openDatabases()
        tree.open("pg", "public", "tables", "stock")
        tree.rightClickPath("pg", fullMatch = false)
        ui.popupMenu().select("Database Server…")
        // The "Databases" tool window on the right leaves a narrow editor, so the test closes it.
        hideDatabases()
        val table = ui.dataTable("(//div[@class='EditorsSplitters']//div[@class='JBTabbedPane']//div[contains(@class, 'Table') and not(contains(@class, 'Header'))])[1]")
        fun sleeping() = table.content().toSortedMap().entries.firstOrNull { row -> row.value.values.any { "pg_sleep" in it } }?.key
        waitFor("The sessions have the long statement", 60.seconds) { runCatching { sleeping() }.getOrNull() != null }
        ScreenReference.paint(ui.editors(), UiTestIde.screenshotDir.resolve("server-sessions.png"))

        table.clickCell(sleeping()!!, 0)
        val yes = "//div[@title='Kill Session']//div[@class='JButton' and @visible_text='Yes']"
        clickUntil("Kill Session", "The question opens") { ui.xx(yes).list().isNotEmpty() }
        ui.x(yes).click()
        waitFor("The statement ends", 60.seconds) { sql("SELECT count(*) FROM pg_stat_activity WHERE query LIKE 'SELECT pg_sleep%'") == "0" }

        val tabs = ui.x("//div[@class='EditorsSplitters']//div[@class='JBTabbedPane']")
        tabs.getAllTexts().first { it.text == "Health" }.click()
        waitFor("The health tab has the values", 60.seconds) { tabs.getAllTexts().map { it.text }.containsAll(listOf("Version", "Uptime", "Database size")) }
        ScreenReference.paint(ui.editors(), UiTestIde.screenshotDir.resolve("server-health.png"))
      }
    }
  }

  private fun ShopDatabase.connection() = SeedConnection("ui-shop", "shop", "SQLITE", file = file.toString())
}
