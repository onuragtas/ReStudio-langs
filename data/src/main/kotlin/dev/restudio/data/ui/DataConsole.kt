package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorOpenRequest
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.InplaceButton
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.api.PlanNode
import dev.restudio.data.api.QueryResult
import dev.restudio.data.console.ConsoleActions
import dev.restudio.data.console.ConsoleSettings
import dev.restudio.data.console.ErrorPolicy
import dev.restudio.data.console.ExplainPlan
import dev.restudio.data.console.ParametersDialog
import dev.restudio.data.console.QueryHistory
import dev.restudio.data.console.QueryHistoryDialog
import dev.restudio.data.console.QueryParameters
import dev.restudio.data.console.SchemaChange
import dev.restudio.data.console.ScriptItem
import dev.restudio.data.console.ScriptParser
import dev.restudio.data.console.ScriptRunner
import dev.restudio.data.console.SqlFormatter
import dev.restudio.data.completion.DataCompletionCache
import dev.restudio.data.model.ConsoleStore
import dev.restudio.data.model.DataConnections
import dev.restudio.data.grid.DataGrid
import dev.restudio.data.grid.GridFiles
import dev.restudio.data.grid.TransactionActions
import dev.restudio.data.model.DataSessions
import dev.restudio.data.model.Transactions
import dev.restudio.data.model.WriteGuard
import dev.restudio.data.model.ResultExport
import dev.restudio.data.model.StatementSplitter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.util.TextRange
import java.nio.file.Path
import java.awt.BorderLayout
import java.awt.FlowLayout
import dev.restudio.data.value.ValueViewer
import java.awt.datatransfer.StringSelection
import java.beans.PropertyChangeListener
import java.io.IOException
import java.nio.file.Files
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The console of one connection. It is not a file on disk; [ConsoleStore] keeps its text. A connection can have more
 * consoles; each has its own [index].
 */
class DataConsoleFile(val connectionId: String, connectionName: String, extension: String, text: String, val index: Int = 1) :
  LightVirtualFile(if (index <= 1) "$connectionName.$extension" else "$connectionName ($index).$extension", fileType(extension), text) {
  init {
    isWritable = true
  }

  companion object {
    /**
     * The file type of the console text. The IDE knows no type for `redis`, `kafka` and `es`. It then gives the unknown
     * type, which is binary, and a binary file has no document. Thus the console falls back to plain text.
     */
    fun fileType(extension: String): com.intellij.openapi.fileTypes.FileType =
      FileTypeManager.getInstance().getFileTypeByExtension(extension).takeUnless { it.isBinary }
      ?: com.intellij.openapi.fileTypes.PlainTextFileType.INSTANCE
  }
}

class DataConsoleEditorProvider : FileEditorProvider, DumbAware {
  override fun accept(project: Project, file: VirtualFile): Boolean = file is DataConsoleFile

  override fun createEditor(project: Project, file: VirtualFile): FileEditor = DataConsoleEditor(project, file as DataConsoleFile)

  override fun getEditorTypeId(): String = "restudio-data-console"

  override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/**
 * A SQL or command editor at the top and the results at the bottom. Each result has its own tab. A new result replaces
 * the result of the selected tab. When the selected tab is pinned, the new result opens a new tab.
 */
class DataConsoleEditor(private val project: Project, private val file: DataConsoleFile) : UserDataHolderBase(), FileEditor {
  private val document = FileDocumentManager.getInstance().getDocument(file) ?: error("The console has no document")
  val editor: EditorEx = EditorFactory.getInstance().createEditor(document, project, file, false) as EditorEx
  private val status = JBLabel(DataBundle.message("console.hint")).apply { border = JBUI.Borders.empty(4, 8) }
  private val tabs = JBTabbedPane()
  private val results = ArrayList<ResultTab>()
  private val viewer = ValueViewer(project, this)
  private val resultSplitter = JBSplitter(false, 0.7f)
  private val searchHolder = JPanel(BorderLayout())
  private val aggregateHolder = JPanel(BorderLayout())
  private val component: JComponent

  /** The result of the selected tab. */
  private val current: ResultTab get() = results.firstOrNull { it.scroll === tabs.selectedComponent } ?: results.first()
  private val tableModel: ResultTableModel get() = current.model
  private val table: JBTable get() = current.table
  private val lastTable: QueryResult.Table? get() = tableModel.table

  /** One result: its rows, its statement and its status line. */
  private inner class ResultTab {
    val model = ResultTableModel()
    val table = JBTable(model).apply {
      autoResizeMode = JBTable.AUTO_RESIZE_OFF
      emptyText.text = DataBundle.message("console.no.result")
      setDefaultRenderer(Any::class.java, ResultCellRenderer(this@ResultTab.model))
      setDefaultEditor(Any::class.java, TypedCellEditor(project, this@ResultTab.model))
      putClientProperty("terminateEditOnFocusLost", true)
    }
    val scroll = JBScrollPane(table)

    /** The shared grid features. The data grid sorts and filters the shown rows of a console result. */
    val grid = DataGrid(project, file.connectionId, table, model, object : DataGrid.Host {
      override fun reload() {
        text?.let { run(it, this@ResultTab) }
      }
    })

    /** The statement of the result, to read the rows again after a submit. */
    var text: String? = null
    var status: String = DataBundle.message("console.hint")
    var pinned = false
    var running: Job? = null

    /** The error of the last run of the tab, or null after a success. */
    var error: String? = null

    /** The script of the run, to stop it before its next statement. */
    @Volatile
    var runner: ScriptRunner? = null

    /** The start of the statement that runs now, from [System.nanoTime], or 0. The timeout reads it. */
    @Volatile
    var statementStart = 0L

    /** True while the session runs a statement of this tab. Only then a stop cancels the statement of the session. */
    @Volatile
    var executing = false

    /** True for a result tab that a script opened. The next script closes it, when it is not pinned. */
    var fromScript = false

    /** True when the tab shows a plan. Its text is a title, not a statement. */
    var plan = false

    private val title = JBLabel()
    val header = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
      isOpaque = false
      add(title)
      add(InplaceButton(IconButton(DataBundle.message("console.tab.close"), AllIcons.Actions.Close, AllIcons.Actions.CloseHovered)) { closeTab(this@ResultTab) })
    }

    init {
      table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting && this === current) showCell() }
      table.columnModel.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting && this === current) showCell() }
      updateTitle()
    }

    fun showStatus(text: String) {
      status = text
      if (this === current) this@DataConsoleEditor.status.text = text
    }

    fun updateTitle() {
      title.text = text?.let(::tabTitle) ?: DataBundle.message("console.result")
      title.icon = if (pinned) AllIcons.General.Pin_tab else null
      // A tooltip on the label takes the mouse clicks, and then a click does not select the tab. Thus the tab has the tooltip.
      tabs.indexOfComponent(scroll).takeIf { it >= 0 }?.let { tabs.setToolTipTextAt(it, text) }
    }
  }

  /** The `@set` variables of this console. */
  private val variables = HashMap<String, String>()

  /** The parameter values that the user typed last, by the parameter key. */
  private val lastValues = HashMap<String, String>()

  /** Asks the values of the parameters. It gives null when the user cancels. The tests replace it. */
  var askParameters: (List<QueryParameters.Parameter>, Map<String, String>) -> Map<String, String>? =
    { parameters, defaults -> ParametersDialog(project, parameters, defaults).ask() }

  private val extension: String get() = file.extension.orEmpty()
  val isSql: Boolean get() = extension == "sql"

  init {
    editor.settings.isLineNumbersShown = true
    DataCompletionCache.getInstance(project).request(file.connectionId)
    val run = RunAction()
    run.withShortcut(DataShortcut.RUN_STATEMENT, editor.contentComponent)
    val toolbar = ActionManager.getInstance().createActionToolbar("ReStudioDataConsole", ConsoleActions.group(this, run), true)
    toolbar.targetComponent = editor.contentComponent

    val resultPanel = JPanel(BorderLayout())
    tabs.filterShortcut { current.grid.search.textEditor }
    val resultActions = DefaultActionGroup(PinAction(), RerunAction().withShortcut(DataShortcut.REFRESH, resultPanel), Separator.getInstance(),
                                           DeleteRowsAction().withShortcut(DataShortcut.DELETE, tabs), RevertAction().withShortcut(DataShortcut.REVERT, resultPanel),
                                           SubmitAction().withShortcut(DataShortcut.SUBMIT, resultPanel), Separator.getInstance())
    DataGrid.toolbarActions(project, file.connectionId, { results.firstOrNull { it.scroll === tabs.selectedComponent }?.grid }) {
      current.text?.let { run(it, current) }
    }.forEach(resultActions::add)
    resultActions.add(Separator.getInstance())
    resultActions.addAll(CopyAction(), ExportAction(), Separator.getInstance(), ValuePanelAction(), dev.restudio.data.ai.AiActions.ExplainError(this))
    val resultToolbar = ActionManager.getInstance().createActionToolbar("ReStudioDataResult", resultActions, true)
    resultToolbar.targetComponent = tabs
    val header = WrapRow(status, JPanel(BorderLayout()).apply {
      add(searchHolder, BorderLayout.WEST)
      add(resultToolbar.component, BorderLayout.CENTER)
    })
    addTab()
    tabs.addChangeListener {
      if (results.isEmpty()) return@addChangeListener
      status.text = current.status
      showGridParts()
      showCell()
    }
    showGridParts()
    viewer.onSave = { bytes -> saveCell(String(bytes, Charsets.UTF_8)) }
    resultSplitter.firstComponent = tabs
    resultPanel.apply {
      add(header, BorderLayout.NORTH)
      add(resultSplitter, BorderLayout.CENTER)
      add(aggregateHolder, BorderLayout.SOUTH)
    }
    val top = JPanel(BorderLayout()).apply {
      add(toolbar.component, BorderLayout.NORTH)
      add(editor.component, BorderLayout.CENTER)
    }
    val split = JBSplitter(true, 0.45f).apply {
      firstComponent = top
      secondComponent = resultPanel
    }
    // A connection with a color or a type shows it around the console.
    component = ConnectionDecor.frame(split, file.connectionId, this)
  }

  /** Shows the search field and the aggregates of the selected tab. */
  private fun showGridParts() {
    val grid = current.grid
    for ((holder, part) in listOf(searchHolder to grid.search, aggregateHolder to grid.aggregates)) {
      if (holder.componentCount == 1 && holder.getComponent(0) === part) continue
      holder.removeAll()
      holder.add(part, BorderLayout.CENTER)
      holder.revalidate()
      holder.repaint()
    }
  }

  private fun addTab(): ResultTab {
    val tab = ResultTab()
    results += tab
    tabs.addTab(null, tab.scroll)
    tabs.setTabComponentAt(tabs.tabCount - 1, tab.header)
    tab.updateTitle()
    tabs.selectedComponent = tab.scroll
    return tab
  }

  /** Closes the tab. The last tab stays, without its result. */
  private fun closeTab(tab: ResultTab) {
    stop(tab, null)
    if (tab.table.isEditing) tab.table.cellEditor?.cancelCellEditing()
    if (results.size == 1) {
      tab.model.set(null)
      tab.text = null
      tab.pinned = false
      tab.updateTitle()
      tab.showStatus(DataBundle.message("console.hint"))
      showCell()
      return
    }
    results -= tab
    tabs.remove(tab.scroll)
  }

  /** The selection, or the statement at the caret. An `@set` line at the caret is one statement. */
  private fun textAtCaret(): String {
    val selection = editor.selectionModel
    if (selection.hasSelection()) return selection.selectedText.orEmpty().trim()
    val offset = editor.caretModel.offset
    if (isSql) {
      val line = document.getLineNumber(offset)
      val lineText = document.charsSequence.subSequence(document.getLineStartOffset(line), document.getLineEndOffset(line)).toString()
      if (ScriptParser.command(lineText) != null) return lineText.trim()
    }
    return StatementSplitter.at(document.charsSequence, offset, linePerStatement = extension in LINE_CONSOLES, requests = extension == "es")
      ?.substring(document.text).orEmpty()
  }

  /** The id of the connection of the console. */
  val connectionId: String get() = file.connectionId

  /** The file extension of the console, for example `sql`. */
  val consoleExtension: String get() = extension

  /** The selection, or the statement at the caret. */
  fun statementAtCaret(): String = textAtCaret()

  /** The text of the line at the caret. */
  fun caretLine(): String {
    val line = document.getLineNumber(editor.caretModel.offset)
    return document.charsSequence.subSequence(document.getLineStartOffset(line), document.getLineEndOffset(line)).toString()
  }

  /** Puts [text] on new lines below the line at the caret, selects it and scrolls to it. It does not run the text. */
  fun insertBelowCaretLine(text: String) {
    val end = document.getLineEndOffset(document.getLineNumber(editor.caretModel.offset))
    val insert = "\n" + text.trimEnd() + "\n"
    WriteCommandAction.runWriteCommandAction(project, DataBundle.message("ai.generate.command"), null, { document.insertString(end, insert) })
    editor.caretModel.moveToOffset(end + 1)
    editor.selectionModel.setSelection(end + 1, end + insert.length - 1)
    editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
  }

  /** The statement and the error of the selected result tab, when its last run failed. */
  fun lastFailure(): Pair<String, String>? {
    val tab = current
    return tab.error?.let { error -> tab.text?.let { it to error } }
  }

  /** Runs the selection, or the statement at the caret. */
  fun runAtCaret() {
    val text = textAtCaret()
    if (text.isBlank()) return
    // A protected connection asks before a statement that changes data or schema.
    if (!ConnectionDecor.allowStatement(project, file.connectionId, extension, text)) return
    run(text)
  }

  fun run(text: String): Job = run(text, null)

  /** Runs [text] into [into], or into the selected tab when it is not pinned, or else into a new tab. */
  private fun run(text: String, into: ResultTab?): Job {
    // A text with @set or @include lines runs as a script, but it shows one result as a single run does.
    val parsed = if (isSql) ScriptParser.parse(text).takeIf { list -> list.any { it !is ScriptItem.Statement } } else null
    val items = if (parsed == null) listOf(ScriptItem.Statement(text)) else expand(parsed, null)
    return items?.let { execute(it, into, text, script = false) } ?: Job().apply { complete() }
  }

  /** Runs each statement of the selection, or of the whole console, one after the other. */
  fun runScript(): Job? {
    val selection = editor.selectionModel
    return runScript(if (selection.hasSelection()) selection.selectedText.orEmpty() else document.text, null)
  }

  /**
   * Runs each statement of [text] as a script, with the error policy of [ConsoleSettings]. [folder] is the folder of the
   * relative `@include` paths; null means the project folder.
   */
  fun runScript(text: String, folder: Path?): Job? {
    if (text.isBlank()) return null
    val items = when {
      isSql -> expand(ScriptParser.parse(text), folder) ?: return null
      else -> {
        val ranges = when (extension) {
          in LINE_CONSOLES -> StatementSplitter.lines(text)
          "es" -> StatementSplitter.requests(text)
          else -> StatementSplitter.split(text)
        }
        ranges.map { ScriptItem.Statement(it.substring(text)) }
      }
    }
    val statements = items.filterIsInstance<ScriptItem.Statement>()
    if (statements.isEmpty() && items.isEmpty()) return null
    // The check reads the statements of the included files too.
    if (!ConnectionDecor.allowStatement(project, file.connectionId, extension, statements.joinToString(if (isSql) ";\n" else "\n") { it.text })) return null
    return execute(items, null, text, script = true)
  }

  /** Replaces the `@include` lines with the items of their files. Shows the error and gives null when a file fails. */
  private fun expand(items: List<ScriptItem>, folder: Path?): List<ScriptItem>? {
    if (items.none { it is ScriptItem.Include }) return items
    val base = folder ?: project.basePath?.let { Path.of(it) }
    return try {
      ScriptRunner.expand(items, { path -> Files.readString(base?.resolve(path) ?: Path.of(path)) })
    }
    catch (e: Exception) {
      current.showStatus(DataBundle.message("console.error", e.message ?: e.javaClass.simpleName))
      null
    }
  }

  /** The SQL text of each parameter that needs a value, or null when the user cancels. */
  private fun askValues(items: List<ScriptItem>): Map<String, String>? {
    if (!isSql) return emptyMap()
    val missing = ScriptRunner.missing(items, variables.keys)
    if (missing.isEmpty()) return emptyMap()
    val typed = askParameters(missing, HashMap(lastValues)) ?: return null
    lastValues.putAll(typed)
    return missing.associate { parameter ->
      val value = typed[parameter.key].orEmpty()
      parameter.key to if (parameter.kind == QueryParameters.Kind.VARIABLE) value else QueryParameters.literal(value)
    }
  }

  /**
   * Runs [items] on the session into [into], or into the selected tab when it is not pinned, or else into a new tab.
   * A [script] shows a summary and a tab for each result with rows. Gives null when the user cancels the parameters.
   */
  private fun execute(items: List<ScriptItem>, into: ResultTab?, title: String, script: Boolean): Job? {
    val values = askValues(items) ?: return null
    if (script) closeScriptTabs()
    val tab = into ?: current.takeUnless { it.pinned } ?: addTab()
    tabs.selectedComponent = tab.scroll
    stop(tab, null)
    saveText()
    tab.text = title
    tab.plan = false
    tab.updateTitle()
    tab.showStatus(DataBundle.message("console.running"))
    val policy = if (script) ConsoleSettings.errorPolicy else ErrorPolicy.CONTINUE
    val commitEvery = ConsoleSettings.commitEvery
    val scriptVariables = HashMap(variables)
    val count = items.count { it is ScriptItem.Statement }
    val id = file.connectionId
    val sessions = DataSessions.getInstance(project)
    val job = sessions.scope.launch {
      val report = runCatching {
        sessions.use(id) { session ->
          val runner = ScriptRunner(session, policy, commitEvery, scriptVariables, values, parameters = isSql)
          tab.runner = runner
          tab.executing = true
          try {
            runner.run(items) { index ->
              tab.statementStart = System.nanoTime()
              if (script) ApplicationManager.getApplication().invokeLater { tab.showStatus(DataBundle.message("script.progress", index, count)) }
            }
          }
          finally {
            tab.executing = false
            tab.statementStart = 0
            tab.runner = null
          }
        }
      }
      val outcomes = report.getOrNull()?.outcomes.orEmpty()
      Transactions.getInstance(project).afterStatements(id, extension, outcomes.filter { it.error == null }.map { it.text })
      val now = System.currentTimeMillis()
      outcomes.forEach { QueryHistory.add(id, QueryHistory.Entry(it.text, now - it.millis, it.millis, it.error)) }
      // The query log gets the statements in the order of the script, with their start times.
      var start = now - outcomes.sumOf { it.millis }
      for (outcome in outcomes) {
        dev.restudio.data.log.QueryLog.getInstance(project).statement(id, file.name, outcome.text, start, outcome.millis, outcome.result, outcome.error)
        start += outcome.millis
      }
      val done = outcomes.filter { it.error == null }.map { it.text }
      if (done.any(SchemaChange::changesNames)) DataCompletionCache.getInstance(project).invalidate(id)
      withContext(Dispatchers.EDT) {
        variables.putAll(scriptVariables)
        showReport(tab, report, script)
        if (done.any(SchemaChange::changesTree)) ConsoleSettings.afterSchemaChange(project, id)
      }
    }
    tab.running = job
    watchTimeout(tab, job)
    return job
  }

  /** Stops the run of [tab] after the query timeout of the connection. The time counts for each statement. */
  private fun watchTimeout(tab: ResultTab, job: Job) {
    val seconds = DataConnections.getInstance().find(file.connectionId)?.queryTimeout ?: 0
    if (seconds <= 0) return
    val watchdog = DataSessions.getInstance(project).scope.launch {
      while (job.isActive) {
        delay(TIMEOUT_CHECK_MILLIS)
        val start = tab.statementStart
        if (start != 0L && System.nanoTime() - start > seconds * 1_000_000_000L) {
          withContext(Dispatchers.EDT) { if (tab.running === job) stop(tab, DataBundle.message("console.timeout", seconds)) }
          return@launch
        }
      }
    }
    job.invokeOnCompletion { watchdog.cancel() }
  }

  /** True when the selected result tab runs a statement. */
  val isRunning: Boolean get() = current.running?.isActive == true

  /** Stops the run of the selected result tab. */
  fun stop() = stop(current, DataBundle.message("console.cancelled"))

  /**
   * Stops the run of [tab]: the script stops before its next statement, and the session cancels the statement that
   * runs now. The tab then shows [reason]; a null reason keeps the status.
   */
  private fun stop(tab: ResultTab, reason: String?) {
    val job = tab.running ?: return
    if (!job.isActive) return
    tab.runner?.cancelled = true
    if (tab.executing) DataSessions.getInstance(project).cancel(file.connectionId)
    job.cancel()
    reason?.let(tab::showStatus)
  }

  /** Closes the result tabs of the last script, except the pinned ones and the selected one. */
  private fun closeScriptTabs() {
    results.filter { it.fromScript && !it.pinned && it !== current }.forEach(::closeTab)
  }

  private fun showReport(tab: ResultTab, report: Result<ScriptRunner.Report>, script: Boolean) {
    val value = report.getOrElse { e -> return show(tab, Result.failure(e)) }
    val outcomes = value.outcomes
    if (!script && outcomes.size == 1) {
      val outcome = outcomes.single()
      return show(tab, outcome.result?.let { Result.success(it) } ?: Result.failure(IllegalStateException(outcome.error)))
    }
    if (outcomes.isEmpty()) {
      tab.model.set(null)
      tab.showStatus(DataBundle.message("script.variables", variables.entries.joinToString(", ") { "${it.key} = ${it.value}" }))
      if (tab === current) showCell()
      return
    }
    // The summary of the script stays in the tab. Each result with rows gets its own tab.
    tab.model.set(ScriptRunner.summary(value))
    TableColumns.fit(tab.table)
    val status = DataBundle.message("script.done", outcomes.size, value.errors, outcomes.sumOf { it.millis })
    val end = when {
      value.cancelled -> DataBundle.message("script.cancelled")
      value.rolledBack -> DataBundle.message("script.rolled.back")
      value.stopped -> DataBundle.message("script.stopped")
      else -> null
    }
    tab.showStatus(listOfNotNull(status, end).joinToString(" "))
    for (outcome in outcomes.filter { it.result is QueryResult.Table }.take(MAX_SCRIPT_TABS)) {
      val resultTab = addTab()
      resultTab.fromScript = true
      resultTab.text = outcome.text
      resultTab.updateTitle()
      show(resultTab, Result.success(outcome.result!!))
    }
    tabs.selectedComponent = tab.scroll
  }

  /** Shows the plan of the selection, or of the statement at the caret, in a result tab. */
  fun explain(analyze: Boolean): Job? {
    if (!isSql) return null
    val text = textAtCaret()
    if (text.isBlank()) return null
    // The analyze runs the statement. It rolls back the changes, but a protected connection still asks.
    if (analyze && !ConnectionDecor.allowStatement(project, file.connectionId, extension, text)) return null
    val values = askValues(listOf(ScriptItem.Statement(text))) ?: return null
    val resolved = ScriptRunner.resolve(text, 1, variables, values).first
    val tab = current.takeUnless { it.pinned } ?: addTab()
    tabs.selectedComponent = tab.scroll
    stop(tab, null)
    tab.text = DataBundle.message(if (analyze) "explain.tab.analyze" else "explain.tab", text)
    tab.plan = true
    tab.updateTitle()
    tab.showStatus(DataBundle.message("console.running"))
    val sessions = DataSessions.getInstance(project)
    val job = sessions.scope.launch {
      val start = System.nanoTime()
      val plan = runCatching {
        sessions.use(file.connectionId) { session ->
          tab.executing = true
          try {
            session.explain(resolved, analyze)
          }
          finally {
            tab.executing = false
          }
        }
      }
      val millis = (System.nanoTime() - start) / 1_000_000
      withContext(Dispatchers.EDT) { showPlan(tab, plan, millis) }
    }
    tab.running = job
    return job
  }

  private fun showPlan(tab: ResultTab, plan: Result<PlanNode?>, millis: Long) {
    val value = plan.getOrElse { e -> return show(tab, Result.failure(e)) }
    if (value == null) {
      tab.model.set(null)
      tab.showStatus(DataBundle.message("explain.unsupported"))
    }
    else {
      val table = ExplainPlan.table(value, millis)
      tab.model.set(table)
      TableColumns.fit(tab.table)
      val hot = ExplainPlan.hotSpots(value)
      tab.showStatus(DataBundle.message("explain.done", table.rows.size, millis) +
                     if (hot.isEmpty()) "" else " " + DataBundle.message("explain.hot.spots", hot.joinToString(", ")))
    }
    if (tab === current) showCell()
  }

  /** Formats the selection, or the whole console, with [SqlFormatter]. */
  fun format() {
    if (!isSql) return
    val selection = editor.selectionModel
    val start = if (selection.hasSelection()) selection.selectionStart else 0
    val end = if (selection.hasSelection()) selection.selectionEnd else document.textLength
    val formatted = SqlFormatter.formatScript(document.getText(TextRange(start, end)))
    if (formatted == document.getText(TextRange(start, end))) return
    WriteCommandAction.runWriteCommandAction(project, DataBundle.message("action.format"), null, { document.replaceString(start, end, formatted) })
  }

  /** Shows the query history of the connection. The chosen statement goes to the caret, or runs. */
  fun showHistory() {
    val dialog = QueryHistoryDialog(project, file.connectionId)
    if (!dialog.showAndGet()) return
    val text = dialog.selected ?: return
    if (dialog.run) {
      if (ConnectionDecor.allowStatement(project, file.connectionId, extension, text)) append(text)
      return
    }
    val offset = editor.caretModel.offset
    WriteCommandAction.runWriteCommandAction(project) { document.insertString(offset, text) }
    editor.caretModel.moveToOffset(offset + text.length)
  }

  /** Opens another console of the connection. */
  fun newConsole() {
    val name = DataConnections.getInstance().find(file.connectionId)?.name ?: file.nameWithoutExtension
    openNew(project, file.connectionId, name, extension)
  }

  private fun show(tab: ResultTab, result: Result<QueryResult>) {
    if (tab.table.isEditing) tab.table.cellEditor?.cancelCellEditing()
    tab.error = result.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
    val value = result.getOrElse { e ->
      tab.showStatus(DataBundle.message("console.error", e.message ?: e.javaClass.simpleName))
      tab.model.set(null)
      if (tab === current) showCell()
      return
    }
    when (value) {
      is QueryResult.Message -> {
        tab.model.set(null)
        tab.showStatus(DataBundle.message("console.message", value.text, value.millis))
      }
      is QueryResult.Table -> {
        // A read-only connection shows the rows without the cell editing.
        val readOnly = DataConnections.getInstance().find(file.connectionId)?.readOnly == true
        tab.model.set(if (readOnly) value.copy(editTarget = null) else value)
        TableColumns.fit(tab.table)
        val rows = if (value.truncated) DataBundle.message("console.rows.truncated", value.rows.size, value.millis)
        else DataBundle.message("console.rows", value.rows.size, value.millis)
        tab.showStatus(if (value.editTarget != null && !readOnly) rows + " " + DataBundle.message("console.editable") else rows)
      }
    }
    if (tab === current) showCell()
  }

  /** Writes the changes of the selected result, then reads its rows again. */
  fun submit(): Job? {
    val tab = current
    if (tab.table.isEditing) tab.table.cellEditor?.stopCellEditing()
    val target = tab.model.table?.editTarget ?: return null
    val edits = tab.model.edits()
    if (edits.isEmpty() || !CellErrors.check(project, tab.table, tab.model)) return null
    if (!ConnectionDecor.allowWrite(project, file.connectionId)) return null
    tab.showStatus(DataBundle.message("console.saving"))
    val sessions = DataSessions.getInstance(project)
    return sessions.scope.launch {
      val result = runCatching { sessions.use(file.connectionId) { it.applyEdits(target, edits) } }
      if (result.isSuccess) Transactions.getInstance(project).markWrite(file.connectionId)
      withContext(Dispatchers.EDT) {
        result.onSuccess { count ->
          val text = tab.text
          if (text != null) run(text, tab).invokeOnCompletion { saved(tab, count) } else saved(tab, count)
        }
        result.onFailure { e -> tab.showStatus(DataBundle.message("console.error", e.message ?: e.javaClass.simpleName)) }
      }
    }
  }

  private fun saved(tab: ResultTab, count: Int) {
    com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
      tab.showStatus(DataBundle.message("console.saved", count))
    }
  }

  /** Shows the selected cell of the selected result in the value panel. */
  private fun showCell() {
    if (resultSplitter.secondComponent == null) return
    val table = table
    val row = table.selectedRow
    val column = table.selectedColumn
    if (row < 0 || column < 0) return viewer.show(null, false)
    val modelRow = table.convertRowIndexToModel(row)
    val modelColumn = table.convertColumnIndexToModel(column)
    val value = tableModel.getValueAt(modelRow, modelColumn) as String
    val text = value.takeUnless { it == ResultTableModel.NULL || it == ResultTableModel.DEFAULT }
    viewer.show(text?.toByteArray(Charsets.UTF_8) ?: ByteArray(0), tableModel.isCellEditable(modelRow, modelColumn))
  }

  /** The value panel changes the cell. The change goes to the database on Submit, like a change in the table. */
  private fun saveCell(text: String) {
    val table = table
    val row = table.selectedRow
    val column = table.selectedColumn
    if (row < 0 || column < 0) return
    tableModel.setValueAt(text, table.convertRowIndexToModel(row), table.convertColumnIndexToModel(column))
    viewer.saved(null)
  }

  /** The result table of the selected tab, for the tests. */
  val resultModel: ResultTableModel get() = tableModel

  /** The grid of the selected tab, for the tests. */
  internal val resultGrid: DataGrid get() = current.grid

  /** The `@set` variables of the console, for the tests. */
  val consoleVariables: Map<String, String> get() = variables

  /** The number of result tabs, for the tests. */
  val resultTabCount: Int get() = results.size

  /** Pins or unpins the selected result tab. */
  fun pinResult(pinned: Boolean) {
    current.pinned = pinned
    current.updateTitle()
  }

  /** Adds [text] at the end of the console, puts the caret on it and runs it. */
  fun append(text: String) {
    appendText(project, file, text)
    runLast(text)
  }

  /** Puts the caret on the last statement, which [appendText] added, and runs [text]. */
  fun runLast(text: String) {
    editor.caretModel.moveToOffset(document.textLength - 1)
    editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
    run(text)
  }

  /** The text of the status line, for the tests. */
  val statusText: String get() = status.text

  /** The data of the result table, for the tests. */
  fun resultRows(): List<List<Any?>> = (0 until tableModel.rowCount).map { row -> (0 until tableModel.columnCount).map { tableModel.getValueAt(row, it) } }

  fun resultColumns(): List<String> = (0 until tableModel.columnCount).map { tableModel.getColumnName(it) }

  private inner class RunAction : DumbAwareAction(DataBundle.message("action.run.statement"), null, AllIcons.Actions.Execute) {
    override fun actionPerformed(e: AnActionEvent) = runAtCaret()
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private inner class PinAction : ToggleAction(DataBundle.message("action.pin.result"), DataBundle.message("action.pin.result.description"), AllIcons.General.Pin_tab), DumbAware {
    override fun isSelected(e: AnActionEvent) = current.pinned
    override fun setSelected(e: AnActionEvent, state: Boolean) = pinResult(state)
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private inner class ValuePanelAction : ToggleAction(DataBundle.message("data.editor.value.panel"), null, AllIcons.Actions.PreviewDetails), DumbAware {
    override fun isSelected(e: AnActionEvent) = resultSplitter.secondComponent != null
    override fun setSelected(e: AnActionEvent, state: Boolean) {
      resultSplitter.secondComponent = if (state) viewer else null
      if (state) showCell()
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  /** Runs the statement of the selected result again. It is off for a statement that can change data. */
  private inner class RerunAction : DumbAwareAction(DataBundle.message("action.rerun.result"), null, AllIcons.Actions.Refresh) {
    override fun update(e: AnActionEvent) {
      val text = current.text
      e.presentation.isEnabled = text != null && !current.plan && !WriteGuard.isWrite(extension, text)
    }

    override fun actionPerformed(e: AnActionEvent) {
      val tab = current
      val text = tab.text ?: return
      tab.table.finishEditing()
      if (!viewer.mayDiscard(DataBundle.message("console.result"))) return
      if (tab.model.hasChanges && Messages.showYesNoDialog(project, DataBundle.message("data.editor.discard"), DataBundle.message("console.result"), null) != Messages.YES) return
      run(text, tab)
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private inner class DeleteRowsAction : DumbAwareAction(DataBundle.message("action.delete.rows"), null, AllIcons.General.Remove) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = tableModel.isEditable && table.selectedRows.isNotEmpty() && !table.isEditing
    }

    override fun actionPerformed(e: AnActionEvent) {
      tableModel.toggleDelete(table.selectedRows.map { table.convertRowIndexToModel(it) }.toIntArray())
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private inner class RevertAction : DumbAwareAction(DataBundle.message("action.revert"), null, AllIcons.Actions.Rollback) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = tableModel.hasChanges
    }

    override fun actionPerformed(e: AnActionEvent) {
      if (table.isEditing) table.cellEditor?.cancelCellEditing()
      tableModel.revert()
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private inner class SubmitAction : DumbAwareAction(DataBundle.message("action.submit"), null, AllIcons.Actions.Commit) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = tableModel.hasChanges || table.isEditing || viewer.hasChanges
    }

    override fun actionPerformed(e: AnActionEvent) {
      if (viewer.saveChanges()) submit()
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private inner class CopyAction : DumbAwareAction(DataBundle.message("action.copy.csv"), null, AllIcons.Actions.Copy) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = lastTable != null
    }

    override fun actionPerformed(e: AnActionEvent) {
      val table = lastTable ?: return
      CopyPasteManager.getInstance().setContents(StringSelection(ResultExport.csv(table)))
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private inner class ExportAction : DumbAwareAction(DataBundle.message("action.export"), null, AllIcons.ToolbarDecorator.Export) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = lastTable != null
    }

    override fun actionPerformed(e: AnActionEvent) {
      val table = lastTable ?: return
      GridFiles.export(project, table, current.grid.style, table.editTarget?.handle?.get("qualified"))
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  override fun getComponent(): JComponent = component
  override fun getPreferredFocusedComponent(): JComponent = editor.contentComponent
  override fun getName(): String = DataBundle.message("console.tab")
  override fun setState(state: FileEditorState) = Unit
  override fun isModified(): Boolean = false
  override fun isValid(): Boolean = !editor.isDisposed
  override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit
  override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit
  override fun getFile(): VirtualFile = file

  private fun saveText() = ConsoleStore.save(file.connectionId, extension, document.text, file.index)

  override fun dispose() {
    TransactionActions.editorClosed(project, file.connectionId)
    results.forEach { stop(it, null) }
    saveText()
    if (!editor.isDisposed) EditorFactory.getInstance().releaseEditor(editor)
  }

  companion object {
    /** The consoles where each line is one command. */
    val LINE_CONSOLES = setOf("redis", "kafka", "rabbitmq", "kubectl")

    /** The title of a result tab: the first line of the statement, cut to a short length. */
    fun tabTitle(text: String): String {
      val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty().replace(Regex("\\s+"), " ")
      return if (line.length > TITLE_LENGTH) line.take(TITLE_LENGTH - 1).trimEnd() + "…" else line
    }

    private const val TITLE_LENGTH = 32
    private const val MAX_SCRIPT_TABS = 10
    private const val TIMEOUT_CHECK_MILLIS = 200L

    /**
     * Opens the console of the connection. An open console of the connection is reused; a new one gets the saved text.
     * With [text], the console adds it at the end and runs it.
     */
    suspend fun open(project: Project, connectionId: String, connectionName: String, extension: String, text: String?, index: Int = 1): DataConsoleEditor? {
      val manager = FileEditorManager.getInstance(project)
      val file = manager.openFiles.filterIsInstance<DataConsoleFile>()
                   .firstOrNull { it.connectionId == connectionId && it.extension == extension && it.index == index }
                 ?: DataConsoleFile(connectionId, connectionName, extension, ConsoleStore.load(connectionId, extension, index), index)
      val editor = manager.openFile(file, FileEditorOpenRequest.withFocus(true)).allEditors.filterIsInstance<DataConsoleEditor>().firstOrNull()
      if (text != null) {
        appendText(project, file, text)
        editor?.runLast(text)
      }
      return editor
    }

    /**
     * Opens one more console of the connection: the first index from 2 that has no open console. A console that the
     * user closed opens again with its saved text.
     */
    fun openNew(project: Project, connectionId: String, connectionName: String, extension: String): DataConsoleFile {
      val manager = FileEditorManager.getInstance(project)
      val open = manager.openFiles.filterIsInstance<DataConsoleFile>().filter { it.connectionId == connectionId && it.extension == extension }.map { it.index }.toSet()
      val index = generateSequence(2) { it + 1 }.first { it !in open }
      val file = DataConsoleFile(connectionId, connectionName, extension, ConsoleStore.load(connectionId, extension, index), index)
      com.intellij.openapi.fileEditor.OpenFileDescriptor(project, file).navigate(true)
      return file
    }

    /** Adds [text] as a new statement at the end of the console file. */
    fun appendText(project: Project, file: DataConsoleFile, text: String) {
      val document = FileDocumentManager.getInstance().getDocument(file) ?: return
      WriteCommandAction.runWriteCommandAction(project) {
        val separator = when {
          document.textLength == 0 -> ""
          document.text.endsWith("\n") -> "\n"
          else -> "\n\n"
        }
        document.insertString(document.textLength, separator + text + "\n")
      }
    }
  }
}
