package dev.restudio.data.ui

import com.intellij.driver.client.Driver
import com.intellij.driver.sdk.ui.components.common.ideFrame
import com.intellij.driver.sdk.ui.components.elements.JTableUiComponent
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.awt.Point
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.time.Duration.Companion.seconds

/** The cell editors of an array of PostgreSQL, of MongoDB and of Elasticsearch. The tests run only with `-Prestudio.data.docker=true`. */
class FieldTypesUiTest {
  @Test
  fun arrayDialogEditsElements() {
    assumeTrue(UiTestIde.docker, "Docker is off")
    val name = "restudio-ui-pg-array"
    val port = Docker.freePort()
    fun sql(text: String) = Docker.run("exec", name, "psql", "-h", "127.0.0.1", "-U", "postgres", "-tAc", text).trim()
    Docker.cleanup(name) {
      Docker.run("run", "-d", "--name", name, "-p", "127.0.0.1:$port:5432", "-e", "POSTGRES_HOST_AUTH_METHOD=trust", "postgres:17")
      Docker.retry { sql("CREATE TABLE IF NOT EXISTS typed (id int PRIMARY KEY, scores int[])") }
      sql("INSERT INTO typed VALUES (1, '{10,20}')")
      val pg = SeedConnection("ui-pg", "pg", "POSTGRESQL", host = "127.0.0.1", port = port, user = "postgres", database = "postgres")
      UiTestIde.run("arrayDialogEditsElements", UiTestIde.newProject("array"), listOf(pg)) {
        val tree = openDatabases()
        tree.open("pg", "public", "tables", "typed")
        tree.doubleClickPath("pg", "public", "tables", "typed", fullMatch = false)
        val table = ui.editorTable()
        waitRows(table, 1)

        val field = "//div[@class='EditorsSplitters']//div[@class='JBTable']//div[@class='ExtendableTextField']"
        edit(table, 1, field)
        val cell = ui.x(field)
        cell.click(Point(cell.component.width - 14, cell.component.height / 2))
        ui.dialog(title = "Edit Array: scores") {
          val list = dataTable("//div[@class='JBTable']")
          waitRows(list, 2)
          edit(list, 1, "//div[@title='Edit Array: scores']//div[@class='ExtendableTextField']", row = 1)
          x("//div[@class='ExtendableTextField']").enterText("25")
          waitFor("The element has the new value", 15.seconds) { list.getValueAt(1, 1) == "25" }
          x("//div[@class='ActionButton' and @accessiblename='Add']").click()
          waitRows(list, 3)
          ScreenReference.paint(x("//div[@class='DialogRootPane']"), UiTestIde.screenshotDir.resolve("array-dialog.png"))
          x("//div[@class='ExtendableTextField']").enterText("30")
          waitFor("The new element has a value", 15.seconds) { list.getValueAt(2, 1) == "30" }
          okButton.click()
        }
        waitFor("The cell has the new array", 15.seconds) { table.getValueAt(0, 1) == "{10,25,30}" }
        ideFrame { action("Submit Changes").click() }
        waitFor("The database has the new array", 30.seconds) { sql("SELECT scores FROM typed") == "{10,25,30}" }
      }
    }
  }

  @Test
  fun mongoCellKeepsType() {
    assumeTrue(UiTestIde.docker, "Docker is off")
    val name = "restudio-ui-mongo-types"
    val port = Docker.freePort()
    fun shell(text: String) = Docker.run("exec", name, "mongosh", "--quiet", "shop", "--eval", text).trim()
    Docker.cleanup(name) {
      Docker.run("run", "-d", "--name", name, "-p", "127.0.0.1:$port:27017", "mongo:8")
      Docker.retry { shell("db.users.replaceOne({_id: 1}, {zip: '01234', at: ISODate('2026-03-04T10:20:30Z'), big: Long(5)}, {upsert: true})") }
      val mongo = SeedConnection("ui-mongo", "docs", "MONGODB", host = "127.0.0.1", port = port)
      UiTestIde.run("mongoCellKeepsType", UiTestIde.newProject("mongo-types"), listOf(mongo)) {
        val tree = openDatabases()
        tree.open("docs", "shop", "users")
        tree.doubleClickPath("docs", "shop", "users", fullMatch = false)
        val table = ui.editorTable()
        waitRows(table, 1)

        val field = "//div[@class='EditorsSplitters']//div[@class='JBTable']//div[@class='ExtendableTextField']"
        edit(table, 1, field)
        ui.x(field).enterText("12345")
        edit(table, 2, field)
        val date = ui.x(field)
        date.click(Point(date.component.width - 14, date.component.height / 2))
        ui.x("//div[@class='DateTimePanel']//div[@class='JButton' and @accessiblename='2026-03-25']").click()
        ui.x("//div[@class='DateTimePanel']//div[@class='JButton' and @visible_text='OK']").click()
        waitFor("The cell has the new date", 15.seconds) { table.getValueAt(0, 2) == "2026-03-25 10:20:30Z" }

        edit(table, 3, field)
        ui.x(field).enterText("x")
        ideFrame { action("Submit Changes").click() }
        ui.dialog(title = "Values That Do Not Fit") { okButton.click() }
        assertEquals("01234", shell("db.users.findOne().zip"))
        edit(table, 3, field)
        ui.x(field).enterText("6")
        ideFrame { action("Submit Changes").click() }
        waitFor("The document has the new values and the old types", 30.seconds) {
          shell("JSON.stringify(db.users.aggregate([{\$project: {_id: 0, zip: 1, at: 1, big: {\$toString: '\$big'}, types: [{\$type: '\$zip'}, {\$type: '\$at'}, {\$type: '\$big'}]}}]).toArray()[0])") ==
            """{"zip":"12345","at":"2026-03-25T10:20:30.000Z","big":"6","types":["string","date","long"]}"""
        }
      }
    }
  }

  @Test
  fun elasticCellUsesMapping() {
    assumeTrue(UiTestIde.docker, "Docker is off")
    val name = "restudio-ui-elastic-types"
    val port = Docker.freePort()
    val client = HttpClient.newHttpClient()
    fun request(method: String, path: String, body: String? = null): String {
      val publisher = if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body)
      val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Content-Type", "application/json").method(method, publisher).build()
      val response = client.send(request, HttpResponse.BodyHandlers.ofString())
      check(response.statusCode() < 400) { response.body() }
      return response.body()
    }
    Docker.cleanup(name) {
      Docker.run("run", "-d", "--name", name, "-p", "127.0.0.1:$port:9200", "-e", "discovery.type=single-node", "-e", "xpack.security.enabled=false",
                 "-e", "ES_JAVA_OPTS=-Xms512m -Xmx512m", "docker.elastic.co/elasticsearch/elasticsearch:8.15.0")
      Docker.retry(seconds = 180) { request("GET", "/_cluster/health?wait_for_status=yellow") }
      request("PUT", "/typed", """{"mappings": {"properties": {"zip": {"type": "keyword"}, "ok": {"type": "boolean"}, "n": {"type": "integer"}}}}""")
      request("PUT", "/typed/_doc/a?refresh=true", """{"zip": "01234", "ok": true, "n": 1}""")
      val elastic = SeedConnection("ui-elastic", "search", "Elasticsearch / OpenSearch", host = "127.0.0.1", port = port)
      UiTestIde.run("elasticCellUsesMapping", UiTestIde.newProject("elastic-types"), listOf(elastic)) {
        val tree = openDatabases()
        tree.open("search", "typed")
        tree.doubleClickPath("search", "typed", fullMatch = false)
        val table = ui.editorTable()
        waitRows(table, 1)

        // The first columns are _index, _id and _score.
        val field = "//div[@class='EditorsSplitters']//div[@class='JBTable']//div[@class='ExtendableTextField']"
        edit(table, 3, field)
        ui.x(field).enterText("12345")
        edit(table, 5, field)
        ui.x(field).enterText("1.5")
        ideFrame { action("Submit Changes").click() }
        ui.dialog(title = "Values That Do Not Fit") { okButton.click() }
        edit(table, 5, field)
        ui.x(field).enterText("7")
        ideFrame { action("Submit Changes").click() }
        waitFor("The document has the new values and the old types", 30.seconds) { request("GET", "/typed/_source/a") == """{"zip":"12345","ok":true,"n":7}""" }
      }
    }
  }

  /** Starts the editor of a cell. A click can get lost while the table loads, so this tries again. */
  private fun Driver.edit(table: JTableUiComponent, column: Int, editor: String, row: Int = 0) {
    waitFor("The cell editor opens", 30.seconds, interval = 1.seconds) {
      if (ui.xx(editor).list().isEmpty()) table.doubleClickCell(row, column)
      ui.xx(editor).list().isNotEmpty()
    }
  }
}
