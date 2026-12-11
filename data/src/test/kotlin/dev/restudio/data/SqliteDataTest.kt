package dev.restudio.data

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.DataSessions
import dev.restudio.data.ui.ConnectionItem
import dev.restudio.data.ui.DataConsoleEditor
import dev.restudio.data.ui.DataConsoleFile
import dev.restudio.data.ui.DataExplorer
import dev.restudio.data.ui.NodeItem
import dev.restudio.data.ui.StateItem
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.command.WriteCommandAction
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

/** The SQL adapter, the console and the tree, against a SQLite file. SQLite needs no server. */
class SqliteDataTest : BasePlatformTestCase() {
  private lateinit var config: ConnectionConfig

  override fun setUp() {
    super.setUp()
    val file = Files.createTempFile("restudio-data", ".db")
    config = ConnectionConfig().apply { name = "shop"; kind = DataKind.SQLITE; this.file = file.toString() }
    DataConnections.getInstance().save(config)
    config.kind.adapter().connect(config, null).use { session ->
      session.execute("CREATE TABLE orders (id INTEGER PRIMARY KEY, customer VARCHAR(40) NOT NULL, total REAL)")
      session.execute("CREATE VIEW big_orders AS SELECT * FROM orders WHERE total > 100")
      for (i in 1..600) session.execute("INSERT INTO orders (customer, total) VALUES ('c$i', ${i * 1.5})")
    }
  }

  override fun tearDown() {
    try {
      FileEditorManager.getInstance(project).openFiles.forEach { FileEditorManager.getInstance(project).closeFile(it) }
      runBlocking { DataSessions.getInstance(project).disconnect(config.id) }
      DataConnections.getInstance().remove(config.id)
    }
    finally {
      super.tearDown()
    }
  }

  fun `test the adapter gives the tables, the views and the columns`() {
    config.kind.adapter().connect(config, null).use { session ->
      val folders = session.children(null)
      assertEquals(listOf("tables", "views"), folders.map { it.name })
      val tables = session.children(folders[0])
      assertEquals(listOf("orders"), tables.map { it.name })
      assertEquals(listOf("big_orders"), session.children(folders[1]).map { it.name })
      val columns = session.children(tables.single())
      assertEquals(listOf("id", "customer", "total"), columns.map { it.name })
      assertEquals(NodeKind.KEY, columns[0].kind)
      assertEquals("varchar(40) not null", columns[1].detail)
      assertEquals("SELECT * FROM \"orders\" LIMIT 100;", session.previewQuery(tables.single()))
    }
  }

  fun `test the adapter limits the rows and reports changes`() {
    config.kind.adapter().connect(config, null).use { session ->
      val all = session.execute("SELECT id, customer FROM orders ORDER BY id") as QueryResult.Table
      assertEquals(500, all.rows.size)
      assertTrue(all.truncated)
      assertEquals(listOf("1", "c1"), all.rows.first())
      val updated = session.execute("UPDATE orders SET total = 0 WHERE id <= 3") as QueryResult.Message
      assertEquals("3 rows changed", updated.text)
      val nulls = session.execute("SELECT NULL AS n") as QueryResult.Table
      assertEquals(listOf(null), nulls.rows.single())
    }
  }

  fun `test the console runs the statement at the caret`() {
    // The light fixture opens each file in a text editor. Thus the test creates the console editor itself.
    val console = DataConsoleEditor(project, DataConsoleFile(config.id, config.name, "sql", ""))
    Disposer.register(testRootDisposable, console)
    val text = "SELECT count(*) AS n FROM orders;\nSELECT customer FROM orders WHERE id = 2;"
    com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) { console.editor.document.setText(text) }
    console.editor.caretModel.moveToOffset(text.length - 3)
    console.runAtCaret()
    waitFor { console.statusText.startsWith("1 rows") }
    assertEquals(listOf("customer"), console.resultColumns())
    assertEquals(listOf(listOf("c2")), console.resultRows())

    console.run("SELECT * FROM missing")
    waitFor { console.statusText.startsWith("Error:") }
    assertTrue(console.statusText, console.statusText.contains("missing"))

    // A table preview goes to the end of the console and runs.
    console.append("SELECT 7 AS seven;")
    waitFor { console.resultColumns() == listOf("seven") }
    val saved = console.editor.document.text
    assertTrue(saved, saved.endsWith("WHERE id = 2;\n\nSELECT 7 AS seven;\n"))

    // The console keeps its text when it closes.
    Disposer.dispose(console)
    assertEquals(saved, dev.restudio.data.model.ConsoleStore.load(config.id, "sql"))
  }

  fun `test the console saves the changed and deleted rows`() {
    val console = DataConsoleEditor(project, DataConsoleFile(config.id, config.name, "sql", ""))
    Disposer.register(testRootDisposable, console)
    console.run("SELECT * FROM orders WHERE id <= 3 ORDER BY id")
    waitFor { console.resultModel.rowCount == 3 }
    val model = console.resultModel
    assertTrue(model.isEditable)
    assertFalse(model.isCellEditable(0, 0))
    assertTrue(model.isCellEditable(0, 1))
    model.setValueAt("Grace", 0, 1)
    model.setValueAt("<null>", 0, 2)
    model.setValueAt("c2", 1, 1)
    model.toggleDelete(intArrayOf(2))
    assertEquals(2, model.edits().size)
    console.submit()
    waitFor { console.statusText == "2 rows saved." }
    assertEquals(listOf(listOf("1", "Grace", "<null>"), listOf("2", "c2", "3.0")), console.resultRows())

    console.run("SELECT o.id, o.customer FROM orders o JOIN orders p ON p.id = o.id")
    waitFor { console.statusText.contains("rows") && console.resultColumns() == listOf("id", "customer") }
    assertFalse(console.resultModel.isEditable)
    console.run("SELECT count(*) AS n FROM orders")
    waitFor { console.resultColumns() == listOf("n") }
    assertFalse(console.resultModel.isEditable)
  }

  fun `test the console completes the tables and columns of the database`() {
    val file = DataConsoleFile(config.id, config.name, "sql", "SELECT cus FROM orders")
    myFixture.openFileInEditor(file)
    myFixture.editor.caretModel.moveToOffset("SELECT cus".length)
    val items = myFixture.completeBasic()
    // The only match is inserted at once.
    if (items == null) assertEquals("SELECT customer FROM orders", myFixture.editor.document.text)
    else assertEquals(listOf("customer"), items.map { it.lookupString })

    WriteCommandAction.runWriteCommandAction(project) { myFixture.editor.document.setText("SELECT * FROM ") }
    myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.textLength)
    assertEquals(listOf("big_orders", "orders"), myFixture.completeBasic()!!.map { it.lookupString }.sorted())
  }

  fun `test the tree loads the rows on expand`() {
    val explorer = DataExplorer(project)
    Disposer.register(testRootDisposable, explorer)
    val tree = explorer.tree
    val connection = (tree.model.root as DefaultMutableTreeNode).children().toList()
      .map { it as DefaultMutableTreeNode }.single { (it.userObject as ConnectionItem).config.id == config.id }
    tree.expandPath(TreePath(connection.path))
    waitFor { connection.childCount == 2 && connection.firstChild.let { (it as DefaultMutableTreeNode).userObject is NodeItem } }
    val tables = connection.firstChild as DefaultMutableTreeNode
    tree.expandPath(TreePath(tables.path))
    waitFor({ (tables.firstChild as DefaultMutableTreeNode).userObject.let { (it as? StateItem)?.text } }) { (tables.firstChild as DefaultMutableTreeNode).userObject !is StateItem }
    assertEquals("orders", ((tables.firstChild as DefaultMutableTreeNode).userObject as NodeItem).node.name)

    tree.selectionPath = TreePath((tables.firstChild as DefaultMutableTreeNode).path)
    explorer.openSelected(preview = true)
    waitFor { FileEditorManager.getInstance(project).openFiles.any { it is DataConsoleFile } }
    val file = FileEditorManager.getInstance(project).openFiles.filterIsInstance<DataConsoleFile>().single()
    assertEquals("SELECT * FROM \"orders\" LIMIT 100;\n", com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(file)!!.text)
  }

  private fun waitFor(state: () -> Any? = { null }, condition: () -> Boolean) {
    val end = System.currentTimeMillis() + 20_000
    while (!condition()) {
      check(System.currentTimeMillis() < end) { "The condition did not become true in 20 seconds: ${state()}" }
      PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
      Thread.sleep(20)
    }
  }
}
