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
import dev.restudio.data.model.ConnectionType
import dev.restudio.data.ui.ConnectionItem
import dev.restudio.data.ui.GroupItem
import dev.restudio.data.ui.ObjectFilter
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import dev.restudio.data.ui.DataConsoleEditor
import dev.restudio.data.ui.DataConsoleFile
import dev.restudio.data.ui.DataExplorer
import dev.restudio.data.ui.NodeItem
import dev.restudio.data.ui.StateItem
import dev.restudio.data.ui.TableDataEditor
import dev.restudio.data.ui.TableDataFile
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

  fun `test difficult names and values`() {
    config.kind.adapter().connect(config, null).use { session ->
      SqlScenario.check(session, SqlScenario.Dialect(SqlScenario.ANSI, "TEXT", "NUMERIC", "TEXT", date = { "'$it'" }, tablesFolder = listOf("tables")))
    }
  }

  fun `test the whole tree opens`() {
    config.kind.adapter().connect(config, null).use { TreeWalk.check(it, mustHaveRows = setOf("tables", "views")) }
  }

  fun `test the adapter gives the tables, the views and the columns`() {
    config.kind.adapter().connect(config, null).use { session ->
      val folders = session.children(null)
      assertEquals(listOf("tables", "views", "indexes", "triggers"), folders.map { it.name })
      val tables = session.children(folders[0])
      assertEquals(listOf("orders"), tables.map { it.name })
      assertEquals(listOf("big_orders"), session.children(folders[1]).map { it.name })
      val columns = session.children(session.children(tables.single()).first())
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
    assertEquals(1, console.resultTabCount)

    // A pinned tab keeps its result: the next run opens a new tab.
    console.pinResult(true)
    console.run("SELECT 8 AS eight")
    waitFor { console.resultColumns() == listOf("eight") }
    assertEquals(2, console.resultTabCount)
    console.run("SELECT 9 AS nine")
    waitFor { console.resultColumns() == listOf("nine") }
    assertEquals(2, console.resultTabCount)
    assertEquals("SELECT a, b FROM t WHERE x = 1…", DataConsoleEditor.tabTitle("\n  SELECT a,  b FROM t WHERE x = 1 AND y = 2\nLIMIT 1"))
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
    // The folders: tables, views, indexes and triggers.
    waitFor { connection.childCount == 4 && connection.firstChild.let { (it as DefaultMutableTreeNode).userObject is NodeItem } }
    val tables = connection.firstChild as DefaultMutableTreeNode
    tree.expandPath(TreePath(tables.path))
    waitFor({ (tables.firstChild as DefaultMutableTreeNode).userObject.let { (it as? StateItem)?.text } }) { (tables.firstChild as DefaultMutableTreeNode).userObject !is StateItem }
    assertEquals("orders", ((tables.firstChild as DefaultMutableTreeNode).userObject as NodeItem).node.name)

    tree.selectionPath = TreePath((tables.firstChild as DefaultMutableTreeNode).path)
    explorer.openSelected(preview = true)
    // A table opens in the data editor with its first page and the total count.
    waitFor { FileEditorManager.getInstance(project).openFiles.any { it is TableDataFile } }
    val file = FileEditorManager.getInstance(project).openFiles.filterIsInstance<TableDataFile>().single()
    // The test editor manager makes only text editors, so the test makes the data editor itself.
    val editor = TableDataEditor(project, file).also { Disposer.register(testRootDisposable, it) }
    waitFor({ editor.pageText }) { editor.loadedRows == 100 && editor.pageText.endsWith("600") }
    assertEquals("1–100 of 600", editor.pageText)
    // The query log has the connect, the page query and its result with the row count.
    val log = dev.restudio.data.log.QueryLog.getInstance(project)
    assertTrue(log.entries(config.id, "").any { it.kind == dev.restudio.data.log.QueryLog.Kind.INFO })
    val page = log.entries(config.id, "orders")
    assertTrue(page.toString(), page.any { it.kind == dev.restudio.data.log.QueryLog.Kind.QUERY && it.text.contains("\"orders\"") })
    assertTrue(page.toString(), page.any { it.kind == dev.restudio.data.log.QueryLog.Kind.RESULT && it.text.startsWith("100 rows retrieved starting from 1 in ") })
    assertEquals("orders", log.sources().getValue(config.id).single().name)

    // Open Console still opens the console of the connection.
    explorer.openSelected(preview = false)
    waitFor { FileEditorManager.getInstance(project).openFiles.any { it is DataConsoleFile } }
  }

  fun `test the tree shows the groups and hides the filtered kinds`() {
    config.group = "Local files"
    DataConnections.getInstance().save(config)
    val explorer = DataExplorer(project)
    Disposer.register(testRootDisposable, explorer)
    val tree = explorer.tree
    val group = (tree.model.root as DefaultMutableTreeNode).children().toList().map { it as DefaultMutableTreeNode }
      .single { (it.userObject as? GroupItem)?.name == "Local files" }
    val connection = group.children().toList().map { it as DefaultMutableTreeNode }.single { (it.userObject as ConnectionItem).config.id == config.id }
    assertTrue(tree.isExpanded(TreePath(group.path)))

    // The filter hides the views folder and the columns folder. A table still shows its other folders.
    explorer.filter.hidden = setOf(ObjectFilter.VIEWS, ObjectFilter.COLUMNS)
    tree.expandPath(TreePath(connection.path))
    // The folders: tables, indexes and triggers.
    waitFor { connection.childCount == 3 && (connection.firstChild as DefaultMutableTreeNode).userObject is NodeItem }
    val tables = connection.firstChild as DefaultMutableTreeNode
    assertEquals("tables", (tables.userObject as NodeItem).node.name)
    tree.expandPath(TreePath(tables.path))
    waitFor { (tables.firstChild as DefaultMutableTreeNode).userObject is NodeItem }
    val orders = tables.firstChild as DefaultMutableTreeNode
    assertEquals("orders", (orders.userObject as NodeItem).node.name)
    tree.expandPath(TreePath(orders.path))
    waitFor { orders.childCount > 0 && (orders.firstChild as DefaultMutableTreeNode).userObject is NodeItem }
    assertEquals(listOf("keys", "foreign keys", "indexes", "triggers"),
                 orders.children().toList().map { ((it as DefaultMutableTreeNode).userObject as NodeItem).node.name })
    explorer.filter.hidden = emptySet()
  }

  fun `test the filter text shows the found objects with their parents and restores the tree`() {
    val (folder, orders) = config.kind.adapter().connect(config, null).use { session ->
      val folder = session.children(null).first()
      folder to session.children(folder).single()
    }
    dev.restudio.data.search.DataSearchIndex.getInstance().put(dev.restudio.data.search.ConnectionIndex(
      config.id, System.currentTimeMillis(), listOf(dev.restudio.data.search.IndexedObject(orders, listOf(folder))), false))
    val explorer = DataExplorer(project)
    Disposer.register(testRootDisposable, explorer)
    val tree = explorer.tree
    fun rows(): List<String> = (0 until tree.rowCount).map { tree.getPathForRow(it).lastPathComponent.toString() }
    fun names(): List<String> = (0 until tree.rowCount).mapNotNull {
      when (val item = (tree.getPathForRow(it).lastPathComponent as DefaultMutableTreeNode).userObject) {
        is ConnectionItem -> item.config.name
        is NodeItem -> item.node.name
        is StateItem -> item.text
        else -> null
      }
    }
    explorer.applyTextFilter("ORD")
    waitFor({ names() }) { names().takeLast(3) == listOf("shop", "tables", "orders") }
    // The found table loads its own rows on expand.
    tree.expandRow(tree.rowCount - 1)
    waitFor({ rows() }) { names().contains("columns") }
    explorer.applyTextFilter("no such object")
    waitFor({ names() }) { names().any { it.contains("no such object") } }
    explorer.applyTextFilter("")
    waitFor({ names() }) { "shop" in names() && "orders" !in names() }
    assertEquals("", explorer.textFilter)
  }

  fun `test a protected connection asks before a change in the console`() {
    config.connectionType = ConnectionType.PROD
    config.confirmWrites = true
    DataConnections.getInstance().save(config)
    val console = DataConsoleEditor(project, DataConsoleFile(config.id, config.name, "sql", ""))
    Disposer.register(testRootDisposable, console)
    val text = "DELETE FROM orders WHERE id = 1;"
    WriteCommandAction.runWriteCommandAction(project) { console.editor.document.setText(text) }
    console.editor.caretModel.moveToOffset(3)
    val old = TestDialogManager.setTestDialog(TestDialog.NO)
    try {
      console.runAtCaret()
      PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
      assertEquals(DataBundle.message("console.hint"), console.statusText)
      // A read needs no answer.
      console.run("SELECT count(*) AS n FROM orders")
      waitFor { console.resultRows() == listOf(listOf("600")) }
      TestDialogManager.setTestDialog(TestDialog.OK)
      console.runAtCaret()
      waitFor({ console.statusText }) { console.statusText.startsWith("1 rows changed") }
      // A read-only connection blocks the change and shows an error.
      config.readOnly = true
      DataConnections.getInstance().save(config)
      var shown: String? = null
      TestDialogManager.setTestDialog { message -> shown = message; Messages.OK }
      console.runAtCaret()
      assertTrue(shown, shown!!.contains("read-only"))
    }
    finally {
      TestDialogManager.setTestDialog(old)
    }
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
