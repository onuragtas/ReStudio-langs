package dev.restudio.data

import com.intellij.icons.AllIcons
import com.intellij.ide.IdeEventQueue
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.RowEdit
import dev.restudio.data.console.ErrorPolicy
import dev.restudio.data.console.ScriptParser
import dev.restudio.data.console.ScriptRunner
import dev.restudio.data.grid.Comparison
import dev.restudio.data.grid.DataGrid
import dev.restudio.data.grid.GridFiles
import dev.restudio.data.grid.GridImport
import dev.restudio.data.grid.GridSql
import dev.restudio.data.grid.VirtualKeys
import dev.restudio.data.grid.VirtualRelations
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.DataSessions
import dev.restudio.data.model.Transactions
import dev.restudio.data.ui.DataConsoleEditor
import dev.restudio.data.ui.DataConsoleFile
import dev.restudio.data.ui.DataShortcut
import dev.restudio.data.ui.ResultTableModel
import dev.restudio.data.ui.TableDataEditor
import dev.restudio.data.ui.TableDataFile
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import javax.swing.JComponent
import javax.swing.JTextField

/**
 * The data grid against a SQLite file: clone, paste, undo and submit in the data editor, the foreign keys, the manual
 * commit mode, the filters and the sort of a console result, and the import of a CSV file.
 */
class SqliteGridTest : BasePlatformTestCase() {
  private lateinit var config: ConnectionConfig
  private val orders = DataNode(NodeKind.TABLE, "orders", mapOf("type" to "TABLE", "table" to "orders"))

  override fun setUp() {
    super.setUp()
    val file = Files.createTempFile("restudio-grid", ".db")
    config = ConnectionConfig().apply { name = "grid"; kind = DataKind.SQLITE; this.file = file.toString() }
    DataConnections.getInstance().save(config)
    config.kind.adapter().connect(config, null).use { session ->
      session.execute("CREATE TABLE customers (id INTEGER PRIMARY KEY, name TEXT)")
      session.execute("CREATE TABLE orders (id INTEGER PRIMARY KEY, customer_id INTEGER REFERENCES customers (id), note TEXT)")
      session.execute("INSERT INTO customers VALUES (1, 'ada'), (2, 'bob')")
      session.execute("INSERT INTO orders VALUES (1, 1, 'first'), (2, 2, 'second'), (3, 2, 'third')")
    }
  }

  override fun tearDown() {
    try {
      TestDialogManager.setTestDialog(TestDialog.DEFAULT)
      FileEditorManager.getInstance(project).openFiles.forEach { FileEditorManager.getInstance(project).closeFile(it) }
      val transactions = Transactions.getInstance(project)
      runBlocking {
        if (transactions.isManual(config.id)) transactions.setManual(config.id, false)
        DataSessions.getInstance(project).disconnect(config.id)
      }
      VirtualRelations.removeFrom(config.id, orders)
      DataConnections.getInstance().remove(config.id)
    }
    finally {
      super.tearDown()
    }
  }

  private fun editor(node: DataNode, where: String = ""): TableDataEditor {
    val file = TableDataFile(config.id, config.name, node).also { it.initialWhere = where }
    return TableDataEditor(project, file).also { Disposer.register(testRootDisposable, it) }
  }

  private fun console(): DataConsoleEditor =
    DataConsoleEditor(project, DataConsoleFile(config.id, config.name, "sql", "")).also { Disposer.register(testRootDisposable, it) }

  /** The note of the order [id], read with a second connection, which sees only committed data. */
  private fun committedNote(id: Int): String? = config.kind.adapter().connect(config, null).use { note(it, id) }

  private fun note(session: DataSession, id: Int): String? =
    (session.execute("SELECT note FROM orders WHERE id = $id") as QueryResult.Table).rows.singleOrNull()?.single()

  private fun count(): Int = config.kind.adapter().connect(config, null).use {
    (it.execute("SELECT count(*) FROM orders") as QueryResult.Table).rows.single().single()!!.toInt()
  }

  fun `test clone, paste, undo, preview and submit in the data editor`() {
    val editor = editor(orders)
    val grid = editor.grid
    waitFor({ editor.pageText }) { editor.loadedRows == 3 && grid.style != null }
    grid.table.changeSelection(0, 2, false, false)
    assertEquals(listOf(3), grid.cloneRows())
    assertEquals(ResultTableModel.DEFAULT, grid.model.getValueAt(3, 0))
    assertEquals(listOf("1", "first"), listOf(grid.model.getValueAt(3, 1), grid.model.getValueAt(3, 2)))
    // The rows of the clipboard start at the focused column. A header line is skipped.
    grid.table.changeSelection(0, 1, false, false)
    assertEquals(listOf(4, 5), grid.pasteRows("customer_id\tnote\n2\tpasted\n1\t\n"))
    assertEquals("pasted", grid.model.getValueAt(4, 2))
    assertEquals(ResultTableModel.NULL, grid.model.getValueAt(5, 2))
    grid.table.changeSelection(1, 2, false, false)
    grid.setSelected { it?.uppercase() }
    assertEquals("SECOND", grid.model.getValueAt(1, 2))
    val preview = grid.previewText()!!.lines()
    assertEquals(listOf(
      "UPDATE \"orders\" SET \"note\" = 'SECOND' WHERE \"id\" = '2';",
      "INSERT INTO \"orders\" (\"customer_id\", \"note\") VALUES ('1', 'first');",
      "INSERT INTO \"orders\" (\"customer_id\", \"note\") VALUES ('2', 'pasted');",
      "INSERT INTO \"orders\" (\"customer_id\", \"note\") VALUES ('1', NULL);",
    ), preview)
    grid.undo()
    assertEquals("second", grid.model.getValueAt(1, 2))
    grid.undo()
    assertEquals(4, grid.model.rowCount)
    grid.redo()
    assertEquals(6, grid.model.rowCount)
    editor.submit()
    waitFor({ editor.pageText }) { editor.loadedRows == 6 && !grid.model.hasChanges }
    assertEquals(6, count())
    // The generated statements of the selected rows run as they are.
    grid.table.changeSelection(4, 0, false, false)
    val delete = grid.generatedText(GridSql.Kind.DELETE)!!
    assertEquals("DELETE FROM \"orders\" WHERE \"id\" = '5';", delete)
  }

  /** Presses the keys of [shortcut] with the focus in [focus]. The IDE finds the action, as for a real key. */
  private fun press(focus: JComponent, shortcut: DataShortcut): Boolean {
    val dispatcher = IdeEventQueue.getInstance().keyEventDispatcher
    val key = KeymapManager.getInstance().activeKeymap.getShortcuts(shortcut.actionId).first()
    dispatcher.updateCurrentContext(focus, key)
    val actions = dispatcher.context.javaClass.getDeclaredMethod("getActions").apply { isAccessible = true }.invoke(dispatcher.context) as List<*>
    for (action in actions.filterIsInstance<AnAction>()) {
      // The other actions of the same keys, such as "Save All", come after the action of the editor.
      val event = TestActionEvent.createTestEvent(action, SimpleDataContext.getProjectContext(project))
      action.update(event)
      if (!event.presentation.isEnabled) return false
      action.actionPerformed(event)
      return true
    }
    return false
  }

  fun `test keys of the data editor`() {
    val editor = editor(orders)
    val table = editor.grid.table
    val model = editor.grid.model
    waitFor({ editor.pageText }) { editor.loadedRows == 3 && editor.grid.style != null }
    // Nothing to submit or to delete.
    assertFalse(press(table, DataShortcut.SUBMIT))
    table.clearSelection()
    assertFalse(press(table, DataShortcut.DELETE))

    assertTrue(press(table, DataShortcut.ADD))
    assertEquals(4, model.rowCount)
    assertTrue(press(table, DataShortcut.REVERT))
    assertEquals(3, model.rowCount)
    table.changeSelection(2, 2, false, false)
    assertTrue(press(table, DataShortcut.CLONE))
    assertEquals(4, model.rowCount)

    // The text in an open cell is a change. The delete keys then belong to the text field.
    table.editCellAt(0, 2)
    val field = table.editorComponent as JTextField
    field.text = "typed"
    assertFalse(press(field, DataShortcut.DELETE))
    assertFalse(press(field, DataShortcut.CLONE))
    assertTrue(press(field, DataShortcut.SUBMIT))
    waitFor({ editor.pageText }) { count() == 4 && committedNote(1) == "typed" && editor.loadedRows == 4 && !model.hasChanges }

    // Refresh asks before it loses a change.
    config.kind.adapter().connect(config, null).use { it.execute("INSERT INTO orders VALUES (9, 1, 'other program')") }
    table.editCellAt(0, 2)
    (table.editorComponent as JTextField).text = "not saved"
    var questions = 0
    TestDialogManager.setTestDialog { questions++; Messages.NO }
    assertTrue(press(table, DataShortcut.REFRESH))
    assertEquals(1, questions)
    assertEquals("not saved", model.getValueAt(0, 2))
    assertTrue(press(table, DataShortcut.REVERT))
    assertTrue(press(table, DataShortcut.REFRESH))
    waitFor({ editor.pageText }) { editor.loadedRows == 5 }
    assertEquals(1, questions)
  }

  fun `test keys of a console result`() {
    val console = console()
    console.append("SELECT id, note FROM orders")
    waitFor({ console.statusText }) { console.resultModel.rowCount == 3 }
    val table = console.resultGrid.table
    config.kind.adapter().connect(config, null).use { it.execute("INSERT INTO orders VALUES (9, 1, 'x')") }
    assertTrue(press(table, DataShortcut.REFRESH))
    waitFor({ console.statusText }) { console.resultModel.rowCount == 4 }
    // The statement does not run a second time when it changes data.
    console.append("UPDATE orders SET note = 'y' WHERE id = 9")
    waitFor({ console.statusText }) { committedNote(9) == "y" && console.resultModel.rowCount == 0 }
    assertFalse(press(console.resultGrid.table, DataShortcut.REFRESH))
  }

  fun `test the foreign keys open the referenced and the referencing rows`() {
    val editor = editor(orders)
    val grid = editor.grid
    waitFor({ grid.relations }) { editor.loadedRows == 3 && grid.relations.isNotEmpty() }
    val relation = grid.relations.single()
    assertEquals(listOf("orders", "customer_id", "customers", "id"), listOf(relation.from.name, relation.fromColumns.single(), relation.to.name, relation.toColumns.single()))
    assertEquals(mapOf("type" to "TABLE", "table" to "customers"), relation.to.path)
    grid.table.changeSelection(1, 1, false, false)
    assertTrue(grid.openReferenced())
    val customersFile = FileEditorManager.getInstance(project).openFiles.filterIsInstance<TableDataFile>().single { it.node.name == "customers" }
    assertEquals("\"id\" = '2'", customersFile.initialWhere)
    val customers = TableDataEditor(project, customersFile).also { Disposer.register(testRootDisposable, it) }
    waitFor { customers.loadedRows == 1 && customers.grid.relations.isNotEmpty() }
    assertEquals("bob", customers.grid.model.getValueAt(0, 1))
    // The customer has two orders.
    customers.grid.openReferencing(customers.grid.relations.single { it.from.name == "orders" }, 0)
    val ordersFile = FileEditorManager.getInstance(project).openFiles.filterIsInstance<TableDataFile>().single { it.node.name == "orders" }
    assertEquals("\"customer_id\" = '2'", ordersFile.initialWhere)
    val referencing = TableDataEditor(project, ordersFile).also { Disposer.register(testRootDisposable, it) }
    waitFor { referencing.loadedRows == 2 }

    // A virtual key navigates as a real key.
    grid.table.changeSelection(0, 2, false, false)
    grid.addVirtualKey("customers.name")
    assertEquals(1, VirtualRelations.of(config.id, orders).size)
    grid.table.changeSelection(0, 2, false, false)
    assertTrue(grid.openReferenced())
    grid.removeVirtualKeys()
    assertEquals(0, VirtualRelations.of(config.id, orders).size)
  }

  fun `test the manual commit mode keeps the changes until commit`() {
    val transactions = Transactions.getInstance(project)
    runBlocking { assertTrue(transactions.setManual(config.id, true)) }
    val console = console()
    console.run("UPDATE orders SET note = 'changed' WHERE id = 1")
    waitFor { transactions.isPending(config.id) }
    assertEquals("first", committedNote(1))
    runBlocking { transactions.finish(config.id, Transactions.Finish.ROLLBACK) }
    assertFalse(transactions.isPending(config.id))
    assertEquals("first", runBlocking { DataSessions.getInstance(project).use(config.id) { note(it, 1) } })

    // A submit of the data editor joins the transaction.
    val editor = editor(orders)
    waitFor { editor.loadedRows == 3 }
    editor.grid.model.setValueAt("edited", 0, 2)
    editor.submit()
    // The submit reads the rows again in the same transaction, so the editor shows the change.
    waitFor { transactions.isPending(config.id) && !editor.grid.model.hasChanges && editor.grid.model.getValueAt(0, 2) == "edited" }
    assertEquals("first", committedNote(1))
    runBlocking { transactions.finish(config.id, Transactions.Finish.COMMIT) }
    assertEquals("edited", committedNote(1))

    // A script does not commit in the manual mode.
    runBlocking {
      DataSessions.getInstance(project).use(config.id) { session ->
        ScriptRunner(session, ErrorPolicy.STOP_ROLLBACK, 0, HashMap(), emptyMap()).run(ScriptParser.parse("UPDATE orders SET note = 's' WHERE id = 2;"))
        assertFalse(session.isAutoCommit())
      }
    }
    assertEquals("second", committedNote(2))

    // The last editor of the connection closes: the user rolls back.
    TestDialogManager.setTestDialog { 1 }
    transactions.markWrite(config.id)
    Disposer.dispose(console)
    Disposer.dispose(editor)
    waitFor { !transactions.isPending(config.id) }
    assertEquals("second", runBlocking { DataSessions.getInstance(project).use(config.id) { note(it, 2) } })

    runBlocking { transactions.setManual(config.id, false) }
    assertTrue(runBlocking { DataSessions.getInstance(project).use(config.id) { it.isAutoCommit() } })
  }

  fun `test the console grid filters, sorts and searches the shown rows`() {
    val console = console()
    console.run("SELECT * FROM orders")
    waitFor { console.resultModel.rowCount == 3 }
    val grid = console.resultGrid
    waitFor { grid.style != null }
    grid.table.changeSelection(1, 1, false, false)
    grid.filterByCell(Comparison.EQUAL)
    assertEquals(2, grid.table.rowCount)
    grid.search.text = "third"
    assertEquals(1, grid.table.rowCount)
    grid.clearFilters()
    assertEquals(3, grid.table.rowCount)
    grid.sortBy(2, false)
    assertEquals("third", grid.table.getValueAt(0, 2))
    grid.sortBy(0, true)
    assertEquals("1", grid.table.getValueAt(0, 0))
    assertEquals(true, grid.sortDirection(0))
    assertNull(grid.sortDirection(2))
    assertEquals(AllIcons.General.ArrowUp, headerIcon(grid, 0))
    assertNull(headerIcon(grid, 2))
    // A click on the header cycles the order: ascending, descending, none.
    grid.table.rowSorter.toggleSortOrder(0)
    assertEquals(false, grid.sortDirection(0))
    assertEquals(AllIcons.General.ArrowDown, headerIcon(grid, 0))
    grid.table.rowSorter.toggleSortOrder(0)
    assertNull(grid.sortDirection(0))
    assertNull(headerIcon(grid, 0))
    grid.sortBy(0, true)
    // The selection of two cells shows the aggregates.
    grid.table.changeSelection(0, 0, false, false)
    grid.table.changeSelection(2, 0, false, true)
    assertEquals("Count: 3  Sum: 6  Avg: 2  Min: 1  Max: 3", grid.aggregates.text)
    grid.hiddenColumns += "note"
    grid.setHideEmptyColumns(false)
    assertEquals(listOf("id", "customer_id"), grid.visibleColumns)
    grid.hiddenColumns.clear()
    grid.setHideEmptyColumns(false)
    assertEquals(listOf("id", "customer_id", "note"), grid.visibleColumns)
  }

  fun `test the data editor filters by a cell and sorts by a column in the database`() {
    val editor = editor(orders)
    val grid = editor.grid
    waitFor { editor.loadedRows == 3 && grid.style != null }
    grid.table.changeSelection(1, 1, false, false)
    grid.filterByCell(Comparison.NOT_EQUAL)
    waitFor({ editor.pageText }) { editor.loadedRows == 1 }
    grid.sortBy(2, false)
    editor.filter("")
    waitFor { editor.loadedRows == 3 }
    assertEquals("third", grid.model.getValueAt(0, 2))
    assertEquals(false, grid.sortDirection(2))
    assertNull(grid.sortDirection(0))
    assertEquals(AllIcons.General.ArrowDown, headerIcon(grid, 2))
    assertNull(headerIcon(grid, 0))
    grid.sortBy(2, true)
    waitFor { editor.loadedRows == 3 }
    assertEquals(AllIcons.General.ArrowUp, headerIcon(grid, 2))
    grid.sortBy(2, null)
    waitFor { editor.loadedRows == 3 }
    assertNull(grid.sortDirection(2))
    assertNull(headerIcon(grid, 2))
    assertEquals(listOf("(\"customer_id\" <> '2' OR \"customer_id\" IS NULL)"), dev.restudio.data.grid.FilterHistory.get(config.id, orders).take(1))
    dev.restudio.data.grid.FilterHistory.clear(config.id, orders)
  }

  fun `test the relation hints, the detail rows, the groups and the tools`() {
    val editor = editor(orders)
    val grid = editor.grid
    waitFor({ grid.hint(0, 1) }) { editor.loadedRows == 3 && grid.hint(0, 1) == "ada" }
    assertEquals("bob", grid.hint(2, 1))
    assertEquals(listOf("2" to 2, "1" to 1), grid.groupCounts(1))

    val customers = editor(DataNode(NodeKind.TABLE, "customers", mapOf("type" to "TABLE", "table" to "customers")))
    waitFor { customers.loadedRows == 2 && customers.grid.incoming().isNotEmpty() }
    customers.grid.table.changeSelection(1, 0, false, false)
    customers.detail.refresh()
    waitFor { customers.detail.rowCount == 2 }

    config.kind.adapter().connect(config, null).use { session ->
      session.execute("CREATE TABLE orders_copy (id INTEGER PRIMARY KEY, customer_id INTEGER, note TEXT)")
      session.execute("INSERT INTO orders_copy VALUES (1, 1, 'first'), (2, 2, 'changed'), (9, 1, 'extra')")
    }
    var compared: String? = null
    grid.compareWith("orders_copy") { compared = it }
    waitFor { compared != null }
    assertEquals(listOf(
      "-- orders compared with orders_copy: 1 rows are equal, 1 rows only in orders, 1 rows only in orders_copy, 1 rows changed.",
      "-- This script makes orders_copy equal to orders.",
      "INSERT INTO \"orders_copy\" (\"id\", \"customer_id\", \"note\") VALUES ('3', '2', 'third');",
      "UPDATE \"orders_copy\" SET \"note\" = 'second' WHERE \"id\" = '2';",
      "DELETE FROM \"orders_copy\" WHERE \"id\" = '9';",
    ), compared!!.lines())

    grid.generateFakeRows(3)
    waitFor { grid.model.rowCount == 6 }
    assertEquals(ResultTableModel.DEFAULT, grid.model.getValueAt(5, 0))
    assertNotNull(grid.model.valueOrNull(5, 2))
    // The new orders belong to customers that exist.
    assertTrue((3..5).all { grid.model.valueOrNull(it, 1) in setOf("1", "2") })
    grid.undo()
    assertEquals(3, grid.model.rowCount)

    val console = console()
    console.run("SELECT 1 AS id, '{\"a\": 1, \"b\": {\"c\": 2}}' AS doc")
    waitFor { console.resultModel.rowCount == 1 }
    assertEquals(listOf("a", "b") to listOf(listOf("1", "{\"c\":2}")), console.resultGrid.expandedJson(1))
  }

  fun `test a virtual key makes a table without a primary key editable`() {
    fun rows() = config.kind.adapter().connect(config, null).use { (it.execute("SELECT * FROM visits ORDER BY 1, 2") as QueryResult.Table).rows }
    config.kind.adapter().connect(config, null).use {
      it.execute("CREATE TABLE visits (no INTEGER, page TEXT)")
      it.execute("INSERT INTO visits VALUES (1, 'a'), (2, 'b'), (2, 'c')")
    }
    val visits = DataNode(NodeKind.TABLE, "visits", mapOf("type" to "TABLE", "table" to "visits"))
    val editor = editor(visits)
    val grid = editor.grid
    waitFor({ editor.pageText }) { editor.loadedRows == 3 && grid.style != null }
    assertNull(grid.model.table!!.editTarget)
    try {
      grid.setVirtualKey("NO")
      waitFor { grid.model.table?.editTarget?.keyColumns == listOf("no") }
      grid.model.setValueAt("changed", 0, 1)
      editor.submit()
      waitFor { !grid.model.hasChanges && grid.model.rowCount == 3 && rows()[0] == listOf("1", "changed") }

      // The key 2 is not unique, so the change is an error and the rows stay.
      var error: String? = null
      TestDialogManager.setTestDialog { message -> error = message; 0 }
      grid.model.setValueAt("wrong", 1, 1)
      editor.submit()
      waitFor { error != null }
      assertEquals(listOf(listOf("1", "changed"), listOf("2", "b"), listOf("2", "c")), rows())
      grid.model.revert()

      grid.removeVirtualKey()
      waitFor { grid.model.table != null && grid.model.table?.editTarget == null }
    }
    finally {
      VirtualKeys.set(config.id, visits, emptyList())
    }
  }

  fun `test pastes the cells that the grid copied`() {
    val editor = editor(orders)
    val grid = editor.grid
    waitFor({ editor.pageText }) { editor.loadedRows == 3 && grid.style != null }
    grid.hiddenColumns += "customer_id"
    grid.setHideEmptyColumns(false)
    grid.table.changeSelection(0, 0, false, false)
    val row = grid.pasteRows("<default>\t<null>\n50\tx\n")
    assertEquals(listOf(ResultTableModel.DEFAULT, ResultTableModel.DEFAULT, ResultTableModel.NULL), (0..2).map { grid.model.getValueAt(row[0], it) })
    assertNull(grid.model.valueOrNull(row[0], 2))
    assertEquals(listOf("50", ResultTableModel.DEFAULT, "x"), (0..2).map { grid.model.getValueAt(row[1], it) })

    // The copy of the new row with the null gives the same cells again.
    grid.table.changeSelection(grid.table.convertRowIndexToView(row[0]), 0, false, false)
    grid.table.changeSelection(grid.table.convertRowIndexToView(row[0]), 1, false, true)
    val clipboard = java.awt.datatransfer.Clipboard("test")
    grid.table.transferHandler.exportToClipboard(grid.table, clipboard, javax.swing.TransferHandler.COPY)
    grid.table.changeSelection(0, 0, false, false)
    val copy = grid.pasteRows(clipboard.getData(java.awt.datatransfer.DataFlavor.stringFlavor) as String)
    assertEquals(1, copy.size)
    assertNull(grid.model.valueOrNull(copy[0], 2))
    assertEquals(ResultTableModel.DEFAULT, grid.model.getValueAt(copy[0], 0))
  }

  fun `test a value that does not fit stops the submit`() {
    val editor = editor(orders)
    val grid = editor.grid
    waitFor({ editor.pageText }) { editor.loadedRows == 3 }
    grid.model.setValueAt("abc", 1, 1)
    val messages = mutableListOf<String>()
    TestDialogManager.setTestDialog { messages += it; com.intellij.openapi.ui.Messages.OK }
    try {
      editor.submit()
      assertTrue(messages.toString(), messages.single().contains("customer_id, row 2: \"abc\" is not a number"))
      // The change stays, and the bad cell is selected.
      assertTrue(grid.model.hasChanges)
      assertEquals(1 to 1, grid.table.selectedRow to grid.table.selectedColumn)
      grid.model.setValueAt("1", 1, 1)
      editor.submit()
      waitFor({ editor.pageText }) { !grid.model.hasChanges }
      assertEquals(1, messages.size)
    }
    finally {
      TestDialogManager.setTestDialog(TestDialog.DEFAULT)
    }
  }

  fun `test the column types of SQLite`() {
    config.kind.adapter().connect(config, null).use {
      TypesScenario.check(it, TypesScenario.SQLITE, "DATETIME")
      TypesScenario.checkLimits(it, TypesScenario.SQLITE_LIMITS)
    }
  }

  fun `test imports a CSV file into the table`() {
    val file = Files.createTempFile("orders", ".csv")
    Files.writeString(file, "﻿ID,Note,extra\n10,imported,x\n11,\"with, comma\",y\n")
    val data = GridFiles.read(file)
    val editor = editor(orders)
    waitFor { editor.loadedRows == 3 }
    val target = editor.grid.model.table!!.editTarget!!
    val mapping = GridImport.mapping(data.columns, listOf("id", "customer_id", "note"))
    assertEquals(listOf("id", "note", null), mapping)
    val edits = GridImport.inserts(data, mapping).map { RowEdit.Insert(it) }
    assertEquals(2, runBlocking { DataSessions.getInstance(project).use(config.id) { it.applyEdits(target, edits) } })
    assertEquals("with, comma", committedNote(11))
  }

  private fun waitFor(state: () -> Any? = { null }, condition: () -> Boolean) {
    val end = System.currentTimeMillis() + 30_000
    while (!condition()) {
      check(System.currentTimeMillis() < end) { "The condition did not become true in 30 seconds: ${state()}" }
      PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
      Thread.sleep(20)
    }
  }

  /** The icon of the header of the model [column]. */
  private fun headerIcon(grid: DataGrid, column: Int): javax.swing.Icon? {
    val view = grid.table.convertColumnIndexToView(column)
    val header = grid.table.tableHeader
    // The header shows the column icon, the filter mark and the order mark.
    val cell = header.defaultRenderer.getTableCellRendererComponent(grid.table, grid.table.getColumnName(view), false, false, -1, view)
    assertEquals(2, (cell as javax.swing.JPanel).componentCount)
    return grid.sortMark(column)
  }
}
