package dev.restudio.data

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.CompletionModel
import dev.restudio.data.api.QueryResult
import dev.restudio.data.console.ConsoleSettings
import dev.restudio.data.console.ErrorPolicy
import dev.restudio.data.console.QueryHistory
import dev.restudio.data.console.ScriptParser
import dev.restudio.data.console.ScriptRunner
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.ConsoleStore
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.DataSessions
import dev.restudio.data.ui.DataConsoleEditor
import dev.restudio.data.ui.DataConsoleFile
import kotlinx.coroutines.runBlocking
import java.nio.file.Files

/** The console features against a SQLite file: stop, timeout, history, parameters, scripts, plans and more consoles. */
class SqliteConsoleTest : BasePlatformTestCase() {
  private lateinit var config: ConnectionConfig
  private val policy = ConsoleSettings.errorPolicy

  override fun setUp() {
    super.setUp()
    val file = Files.createTempFile("restudio-console", ".db")
    config = ConnectionConfig().apply { name = "shop"; kind = DataKind.SQLITE; this.file = file.toString() }
    DataConnections.getInstance().save(config)
    config.kind.adapter().connect(config, null).use { session ->
      session.execute("CREATE TABLE orders (id INTEGER PRIMARY KEY, customer TEXT NOT NULL, total REAL)")
      for (i in 1..20) session.execute("INSERT INTO orders (customer, total) VALUES ('c$i', $i)")
    }
  }

  override fun tearDown() {
    try {
      ConsoleSettings.errorPolicy = policy
      FileEditorManager.getInstance(project).openFiles.forEach { FileEditorManager.getInstance(project).closeFile(it) }
      runBlocking { DataSessions.getInstance(project).disconnect(config.id) }
      DataConnections.getInstance().remove(config.id)
    }
    finally {
      super.tearDown()
    }
  }

  private fun console(index: Int = 1): DataConsoleEditor =
    DataConsoleEditor(project, DataConsoleFile(config.id, config.name, "sql", "", index)).also { Disposer.register(testRootDisposable, it) }

  private fun count(session: dev.restudio.data.api.DataSession): String? =
    (session.execute("SELECT count(*) FROM orders") as QueryResult.Table).rows.single().single()

  fun `test stop cancels a long statement and the session works after it`() {
    val console = console()
    console.run(LONG_QUERY)
    waitFor { console.isRunning }
    Thread.sleep(300)
    val start = System.currentTimeMillis()
    console.stop()
    assertEquals("Cancelled.", console.statusText)
    waitFor { !console.isRunning }
    // The session is free again: the next statement runs at once.
    console.run("SELECT 1 AS one")
    waitFor { console.resultColumns() == listOf("one") }
    assertTrue("The cancel took too long", System.currentTimeMillis() - start < 10_000)
  }

  fun `test the query timeout stops a statement`() {
    config.queryTimeout = 1
    DataConnections.getInstance().save(config)
    val console = console()
    console.run(LONG_QUERY)
    waitFor({ console.statusText }) { console.statusText.startsWith("Stopped") }
    assertTrue(console.statusText, console.statusText.contains("1 s"))
    console.run("SELECT 2 AS two")
    waitFor { console.resultColumns() == listOf("two") }
  }

  fun `test the history keeps each run`() {
    QueryHistory.clear(config.id)
    val console = console()
    console.run("SELECT customer FROM orders WHERE id = 3")
    waitFor { console.resultRows() == listOf(listOf("c3")) }
    console.run("SELECT * FROM missing")
    waitFor { console.statusText.startsWith("Error:") }
    val entries = QueryHistory.entries(config.id)
    assertEquals(listOf("SELECT * FROM missing", "SELECT customer FROM orders WHERE id = 3"), entries.map { it.text })
    assertNotNull(entries[0].error)
    assertNull(entries[1].error)
    assertEquals(1, QueryHistory.search(config.id, "customer id").size)
  }

  fun `test parameters and variables ask once and keep their values`() {
    val console = console()
    var asked: List<String> = emptyList()
    console.askParameters = { parameters, _ ->
      asked = parameters.map { it.key }
      mapOf("first" to "3", "?1" to "c5")
    }
    console.run("SELECT id FROM orders WHERE id = :first OR customer = ? ORDER BY id")
    waitFor { console.resultRows() == listOf(listOf("3"), listOf("5")) }
    assertEquals(listOf("first", "?1"), asked)

    // An @set line at the caret sets a variable. A statement then uses it without a question.
    val text = "@set limit = 2\nSELECT id FROM orders ORDER BY id LIMIT \${limit};"
    WriteCommandAction.runWriteCommandAction(project) { console.editor.document.setText(text) }
    console.editor.caretModel.moveToOffset(3)
    console.runAtCaret()
    waitFor { console.consoleVariables["limit"] == "2" }
    console.askParameters = { _, _ -> fail("No question was expected"); null }
    console.editor.caretModel.moveToOffset(text.length - 2)
    console.runAtCaret()
    waitFor { console.resultRows() == listOf(listOf("1"), listOf("2")) }

    // A cancel of the question runs nothing.
    console.askParameters = { _, _ -> null }
    val before = console.statusText
    console.run("SELECT :x")
    PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
    assertEquals(before, console.statusText)
  }

  fun `test the script runner stops and rolls back or goes on`() {
    val script = ScriptParser.parse("INSERT INTO orders (customer) VALUES ('a');\nINSERT INTO missing VALUES (1);\nINSERT INTO orders (customer) VALUES ('b');")
    config.kind.adapter().connect(config, null).use { session ->
      val rolledBack = ScriptRunner(session, ErrorPolicy.STOP_ROLLBACK, 0, HashMap(), emptyMap()).run(script)
      assertTrue(rolledBack.rolledBack)
      assertEquals(2, rolledBack.outcomes.size)
      assertEquals("20", count(session))

      val kept = ScriptRunner(session, ErrorPolicy.STOP_COMMIT, 0, HashMap(), emptyMap()).run(script)
      assertTrue(kept.stopped && !kept.rolledBack)
      assertEquals("21", count(session))

      val all = ScriptRunner(session, ErrorPolicy.CONTINUE, 0, HashMap(), emptyMap()).run(script)
      assertFalse(all.stopped)
      assertEquals(1, all.errors)
      assertEquals("23", count(session))

      // A commit every statement keeps the first insert when a later one fails.
      val batches = ScriptRunner(session, ErrorPolicy.STOP_ROLLBACK, 1, HashMap(), emptyMap()).run(script)
      assertTrue(batches.rolledBack)
      assertEquals("24", count(session))

      // The @set values of a script go into the next statements.
      val variables = HashMap<String, String>()
      val report = ScriptRunner(session, ErrorPolicy.STOP_ROLLBACK, 0, variables, emptyMap())
        .run(ScriptParser.parse("@set who = 'zed'\nINSERT INTO orders (customer) VALUES (\${who});\nSELECT count(*) FROM orders WHERE customer = :who;"))
      assertEquals(listOf(listOf("1")), (report.outcomes.last().result as QueryResult.Table).rows)
      assertEquals("'zed'", variables["who"])
    }
  }

  fun `test the console runs a script into tabs`() {
    ConsoleSettings.errorPolicy = ErrorPolicy.CONTINUE
    val console = console()
    val text = "SELECT count(*) AS n FROM orders;\nUPDATE orders SET total = 0 WHERE id = 1;\nSELECT * FROM missing;\nSELECT customer FROM orders WHERE id = 2;"
    WriteCommandAction.runWriteCommandAction(project) { console.editor.document.setText(text) }
    console.runScript()
    waitFor({ console.statusText }) { console.statusText.startsWith("4 statements") }
    assertTrue(console.statusText, console.statusText.contains("1 errors"))
    // The summary tab and one tab for each result with rows.
    assertEquals(3, console.resultTabCount)
    assertEquals(4, console.resultModel.rowCount)
    assertEquals("1 rows changed", console.resultRows()[1][2])

    // A new script closes the result tabs of the last script.
    console.runScript()
    waitFor({ console.statusText }) { console.statusText.startsWith("4 statements") }
    assertEquals(3, console.resultTabCount)
  }

  fun `test a dangerous statement asks first`() {
    val console = console()
    WriteCommandAction.runWriteCommandAction(project) { console.editor.document.setText("DELETE FROM orders;") }
    var shown: String? = null
    val old = TestDialogManager.setTestDialog { message -> shown = message; com.intellij.openapi.ui.Messages.NO }
    try {
      console.runAtCaret()
      PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
      assertTrue(shown, shown!!.contains("DELETE without WHERE"))
      assertEquals(DataBundle.message("console.hint"), console.statusText)
      TestDialogManager.setTestDialog(TestDialog.OK)
      console.runAtCaret()
      waitFor { console.statusText.startsWith("20 rows changed") }
    }
    finally {
      TestDialogManager.setTestDialog(old)
    }
  }

  fun `test explain shows the plan of SQLite`() {
    val console = console()
    WriteCommandAction.runWriteCommandAction(project) { console.editor.document.setText("SELECT * FROM orders WHERE id = 3") }
    console.explain(analyze = false)
    waitFor({ console.statusText }) { console.statusText.contains("plan steps") }
    val rows = console.resultRows()
    assertEquals("Query", rows[0][0])
    assertTrue(rows.toString(), rows[1][0].toString().contains("SEARCH orders"))
  }

  fun `test more consoles keep their own text`() {
    val second = console(2)
    assertEquals("shop (2).sql", second.getFile().name)
    WriteCommandAction.runWriteCommandAction(project) { second.editor.document.setText("SELECT 2;") }
    Disposer.dispose(second)
    assertEquals("SELECT 2;", ConsoleStore.load(config.id, "sql", 2))
    assertEquals("", ConsoleStore.load(config.id, "sql"))
    // An empty extra console has no file.
    val third = console(3)
    Disposer.dispose(third)
    ConsoleStore.save(config.id, "sql", "", 2)
    assertEquals("", ConsoleStore.load(config.id, "sql", 2))
  }

  fun `test the completion model has the foreign keys`() {
    config.kind.adapter().connect(config, null).use { session ->
      session.execute("CREATE TABLE lines (order_id INTEGER REFERENCES orders (id), n INTEGER)")
      val keys = session.completionModel().foreignKeys
      assertEquals(listOf(CompletionModel.ForeignKey(null, "lines", listOf("order_id"), null, "orders", listOf("id"))), keys)
    }
  }

  fun `test formats the console`() {
    val console = console()
    WriteCommandAction.runWriteCommandAction(project) { console.editor.document.setText("select id from orders where id = 1 and total > 2") }
    console.format()
    assertEquals("SELECT id\nFROM orders\nWHERE id = 1\n  AND total > 2", console.editor.document.text)
  }

  private fun waitFor(state: () -> Any? = { null }, condition: () -> Boolean) {
    val end = System.currentTimeMillis() + 30_000
    while (!condition()) {
      check(System.currentTimeMillis() < end) { "The condition did not become true in 30 seconds: ${state()}" }
      PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
      Thread.sleep(20)
    }
  }

  companion object {
    /** A query that runs for a long time on SQLite. */
    const val LONG_QUERY = "WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x + 1 FROM c WHERE x < 3000000000) SELECT count(*) FROM c"
  }
}
