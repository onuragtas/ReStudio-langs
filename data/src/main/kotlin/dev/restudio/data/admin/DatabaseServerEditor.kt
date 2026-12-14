package dev.restudio.data.admin

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.CollectionListModel
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.ui.withShortcut
import dev.restudio.data.ui.DataShortcut
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataSessions
import dev.restudio.data.schema.requireJdbc
import dev.restudio.data.schema.sqlDialect
import dev.restudio.data.ui.ConnectionDecor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.beans.PropertyChangeListener
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.ListSelectionModel
import javax.swing.SpinnerNumberModel
import javax.swing.Timer
import javax.swing.table.AbstractTableModel

/** The server tools of one SQL connection in an editor tab. It is not a file on disk. */
class DatabaseServerFile(val connectionId: String, val connectionName: String) :
  LightVirtualFile(DataBundle.message("admin.tab", connectionName), PlainTextFileType.INSTANCE, "") {
  init {
    isWritable = false
  }

  override fun equals(other: Any?) = other is DatabaseServerFile && other.connectionId == connectionId
  override fun hashCode() = connectionId.hashCode()

  companion object {
    /** Opens the server tab of the connection, or selects it when it is open. */
    fun open(project: Project, connectionId: String, connectionName: String) {
      val open = FileEditorManager.getInstance(project).openFiles.filterIsInstance<DatabaseServerFile>().firstOrNull { it.connectionId == connectionId }
      OpenFileDescriptor(project, open ?: DatabaseServerFile(connectionId, connectionName)).navigate(true)
    }
  }
}

class DatabaseServerEditorProvider : FileEditorProvider, DumbAware {
  override fun accept(project: Project, file: VirtualFile): Boolean = file is DatabaseServerFile
  override fun createEditor(project: Project, file: VirtualFile): FileEditor = DatabaseServerEditor(project, file as DatabaseServerFile)
  override fun getEditorTypeId(): String = "restudio-database-server"
  override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/**
 * The server editor of a SQL connection. The tabs show the sessions (with cancel and kill), the lock waits with the
 * blocking chain, the users and roles, the health dashboard and the maintenance statements.
 */
class DatabaseServerEditor(private val project: Project, private val file: DatabaseServerFile) : UserDataHolderBase(), FileEditor {
  private val sessions = DataSessions.getInstance(project)
  private val dialect: JdbcDialect = DataConnections.getInstance().find(file.connectionId)?.sqlDialect ?: JdbcDialect.POSTGRESQL
  private val tabs = JBTabbedPane()
  private val root = JPanel(BorderLayout())
  private val framed = ConnectionDecor.frame(root, file.connectionId, this)
  private val readOnly: Boolean get() = DataConnections.getInstance().find(file.connectionId)?.readOnly == true

  // Sessions
  private val sessionModel = AdminTableModel(listOf("id", "user", "database", "application", "client", "state", "seconds", "wait", "query", "own")
                                               .map { DataBundle.message("admin.column.$it") }, numeric = setOf(6))
  private val sessionTable = AdminTableModel.table(sessionModel)
  private val sessionQuery = queryArea()

  // Locks
  private val lockModel = AdminTableModel(listOf("waiting", "user", "query", "seconds", "lock", "blocking", "blocking.user", "blocking.state",
                                                 "blocking.query", "chain").map { DataBundle.message("admin.column.$it") }, numeric = setOf(3))
  private val lockTable = AdminTableModel.table(lockModel)
  private val lockStatus = JBLabel()

  // Users
  private val userModel = AdminTableModel(listOf("name", "host", "kind", "attributes", "member").map { DataBundle.message("admin.column.$it") })
  private val userTable = AdminTableModel.table(userModel)
  private val privilegeModel = AdminTableModel(listOf(DataBundle.message("admin.column.privileges")))

  // Health
  private val metricModel = AdminTableModel(listOf(DataBundle.message("admin.column.name"), DataBundle.message("admin.column.value")))
  private val longModel = AdminTableModel(listOf("id", "user", "seconds", "query").map { DataBundle.message("admin.column.$it") }, numeric = setOf(2))
  private val replicaModel = AdminTableModel(listOf("replica", "state", "sync", "lag").map { DataBundle.message("admin.column.$it") })
  private val longSeconds = JSpinner(SpinnerNumberModel(5, 1, 86_400, 1))
  private var lastTransactions: Long? = null
  private var lastMillis = 0L

  // Maintenance
  private val schemaBox = ComboBox<SchemaRef>()
  private val tableModel = CollectionListModel<String>()
  private val tableList = JBList(tableModel).apply { selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION }
  private val operationBox = ComboBox(MaintenanceOperation.of(dialect).toTypedArray())
  private val output = queryArea()
  private val runButton = JButton(DataBundle.message("admin.maintenance.run"))

  // Auto refresh of the sessions, the locks and the health tabs.
  private val refreshBox = ComboBox(REFRESH_SECONDS.toTypedArray()).apply {
    renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: Int ->
      if (it == 0) DataBundle.message("admin.refresh.off") else DataBundle.message("admin.refresh.every", it)
    }
  }
  private val timer = Timer(1000) { autoRefresh() }
  private var busy = false
  private var lastAuto = 0L

  init {
    val top = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
      border = JBUI.Borders.empty(2, 4)
      add(JButton(DataBundle.message("admin.search.action")).apply { addActionListener { ValueSearchDialog.show(project, file.connectionId, file.connectionName, null) } })
      add(JBLabel(DataBundle.message("admin.refresh.auto")))
      add(refreshBox)
    }
    root.add(top, BorderLayout.NORTH)
    root.add(tabs, BorderLayout.CENTER)
    if (AdminSql.hasSessions(dialect)) {
      tabs.addTab(DataBundle.message("admin.sessions"), sessionsPanel())
      tabs.addTab(DataBundle.message("admin.locks"), locksPanel())
    }
    if (AdminSql.hasUsers(dialect)) {
      tabs.addTab(DataBundle.message("admin.users"), usersPanel())
      tabs.addTab(DataBundle.message("admin.health"), healthPanel())
      tabs.addTab(DataBundle.message("admin.maintenance"), maintenancePanel())
    }
    if (tabs.tabCount == 0) tabs.addTab(DataBundle.message("admin.sessions"), JBLabel(DataBundle.message("admin.unsupported"), JBLabel.CENTER))
    tabs.addChangeListener { loadSelected() }
    timer.start()
    loadSelected()
  }

  private fun tabTitle(): String = tabs.getTitleAt(tabs.selectedIndex.coerceAtLeast(0))

  /** Loads the data of the selected tab. */
  private fun loadSelected() {
    when (tabTitle()) {
      DataBundle.message("admin.sessions") -> if (AdminSql.hasSessions(dialect)) loadSessions()
      DataBundle.message("admin.locks") -> loadLocks()
      DataBundle.message("admin.users") -> loadUsers()
      DataBundle.message("admin.health") -> loadHealth()
      DataBundle.message("admin.maintenance") -> if (schemaBox.itemCount == 0) loadSchemas()
    }
  }

  private fun autoRefresh() {
    val seconds = refreshBox.item ?: 0
    if (seconds == 0 || busy || System.currentTimeMillis() - lastAuto < seconds * 1000L) return
    if (!root.isShowing) return
    val title = tabTitle()
    if (title != DataBundle.message("admin.sessions") && title != DataBundle.message("admin.locks") && title != DataBundle.message("admin.health")) return
    lastAuto = System.currentTimeMillis()
    loadSelected()
  }

  /** Runs [block] with the server data in the background, then [done] on the EDT. An error shows in a dialog. */
  private fun <T> background(block: (AdminData) -> T, done: (T) -> Unit) {
    busy = true
    sessions.scope.launch {
      val result = runCatching { sessions.use(file.connectionId) { block(AdminData(it.requireJdbc())) } }
      withContext(Dispatchers.EDT) {
        busy = false
        result.onSuccess(done)
        result.onFailure { e ->
          // An error stops the auto refresh, so the same error does not show again and again.
          refreshBox.item = 0
          runButton.isEnabled = true
          Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, DataBundle.message("admin.error"))
        }
      }
    }
  }

  private fun toolbar(vararg actions: DumbAwareAction, target: JComponent): JComponent =
    ActionManager.getInstance().createActionToolbar("ReStudioDatabaseServer", DefaultActionGroup(*actions), true).also { it.targetComponent = target }.component

  private fun action(key: String, icon: javax.swing.Icon, enabled: () -> Boolean = { true }, run: () -> Unit) =
    object : DumbAwareAction(DataBundle.message(key), null, icon) {
      override fun getActionUpdateThread() = ActionUpdateThread.EDT
      override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = enabled()
      }
      override fun actionPerformed(e: AnActionEvent) = run()
    }

  private fun queryArea() = JBTextArea().apply {
    isEditable = false
    lineWrap = true
    font = JBUI.Fonts.create(java.awt.Font.MONOSPACED, font.size)
  }

  // Sessions

  private fun sessionsPanel(): JComponent {
    val cancel = action("admin.session.cancel", AllIcons.Actions.Suspend, { !readOnly && dialect != JdbcDialect.SQLSERVER && sessionTable.selectedRowCount > 0 }) {
      killSessions(cancelOnly = true)
    }
    val kill = action("admin.session.kill", AllIcons.Actions.Cancel, { !readOnly && sessionTable.selectedRowCount > 0 }) { killSessions(cancelOnly = false) }
    sessionTable.selectionModel.addListSelectionListener {
      sessionQuery.text = sessionTable.selectedRow.takeIf { it >= 0 }?.let { sessionModel.value(sessionTable.convertRowIndexToModel(it), 8) }.orEmpty()
    }
    return JPanel(BorderLayout()).apply {
      add(toolbar(action("admin.refresh", AllIcons.Actions.Refresh) { loadSessions() }.withShortcut(DataShortcut.REFRESH, sessionTable), cancel, kill, target = sessionTable), BorderLayout.NORTH)
      add(JBSplitter(true, 0.75f).apply {
        firstComponent = JBScrollPane(sessionTable)
        secondComponent = JBScrollPane(sessionQuery)
      }, BorderLayout.CENTER)
    }
  }

  private fun loadSessions() = background({ it.sessions() }) { sessionModel.set(it.rows) }

  /** Cancels the statements or ends the selected sessions, after a question. The session of the IDE is not ended. */
  private fun killSessions(cancelOnly: Boolean) {
    val rows = sessionTable.selectedRows.map { sessionTable.convertRowIndexToModel(it) }
    if (rows.any { sessionModel.value(it, 9) == "*" }) {
      Messages.showErrorDialog(project, DataBundle.message("admin.session.own"), DataBundle.message("admin.error"))
      return
    }
    kill(rows.map { sessionModel.value(it, 0) }, cancelOnly) { loadSessions() }
  }

  private fun kill(ids: List<String>, cancelOnly: Boolean, done: () -> Unit) {
    if (ids.isEmpty()) return
    val title = DataBundle.message(if (cancelOnly) "admin.session.cancel" else "admin.session.kill")
    val question = DataBundle.message(if (cancelOnly) "admin.session.cancel.confirm" else "admin.session.kill.confirm", ids.size, ids.joinToString(", "))
    if (Messages.showYesNoDialog(project, question, title, Messages.getWarningIcon()) != Messages.YES) return
    if (!ConnectionDecor.allowWrite(project, file.connectionId, confirmed = true)) return
    background({ data -> ids.forEach { data.kill(it, cancelOnly) } }) { done() }
  }

  // Locks

  private fun locksPanel(): JComponent {
    val kill = action("admin.lock.kill", AllIcons.Actions.Cancel, { !readOnly && lockTable.selectedRowCount > 0 }) {
      val ids = lockTable.selectedRows.map { lockModel.value(lockTable.convertRowIndexToModel(it), 5) }.distinct()
      kill(ids, cancelOnly = false) { loadLocks() }
    }
    return JPanel(BorderLayout()).apply {
      add(JPanel(BorderLayout()).apply {
        add(toolbar(action("admin.refresh", AllIcons.Actions.Refresh) { loadLocks() }.withShortcut(DataShortcut.REFRESH, lockTable), kill, target = lockTable), BorderLayout.WEST)
        add(lockStatus, BorderLayout.CENTER)
      }, BorderLayout.NORTH)
      add(JBScrollPane(lockTable), BorderLayout.CENTER)
    }
  }

  private fun loadLocks() = background({ it.locks() }) { locks ->
    val waits = locks.rows.map { LockWait(it[0], it[5]) }
    lockModel.set(locks.rows.map { it + LockChains.chain(it[0], waits).joinToString(" → ") })
    val roots = LockChains.roots(waits)
    lockStatus.text = if (waits.isEmpty()) DataBundle.message("admin.lock.none") else DataBundle.message("admin.lock.roots", roots.joinToString(", ").ifEmpty { "-" })
  }

  // Users

  private fun usersPanel(): JComponent {
    val selected = { userTable.selectedRowCount == 1 }
    val writable = { !readOnly }
    userTable.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) loadPrivileges() }
    val actions = arrayOf(
      action("admin.refresh", AllIcons.Actions.Refresh) { loadUsers() }.withShortcut(DataShortcut.REFRESH, userTable),
      action("admin.user.create", AllIcons.General.Add, writable) { createUser() },
      action("admin.grant", AllIcons.Actions.Checked, { writable() && selected() }) { grant(revoke = false) },
      action("admin.revoke", AllIcons.Actions.Rollback, { writable() && selected() }) { grant(revoke = true) },
      action("admin.user.drop", AllIcons.General.Remove, { writable() && selected() }) { dropUser() },
    )
    return JPanel(BorderLayout()).apply {
      add(toolbar(*actions, target = userTable), BorderLayout.NORTH)
      add(JBSplitter(true, 0.6f).apply {
        firstComponent = JBScrollPane(userTable)
        secondComponent = JBScrollPane(AdminTableModel.table(privilegeModel))
      }, BorderLayout.CENTER)
    }
  }

  private fun selectedAccount(): Account? {
    val row = userTable.selectedRow.takeIf { it >= 0 }?.let(userTable::convertRowIndexToModel) ?: return null
    return Account(userModel.value(row, 0), userModel.value(row, 1))
  }

  private fun loadUsers() = background({ it.users() }) { users ->
    userModel.set(users.rows.map { row -> row.mapIndexed { i, v -> if (i == 2) DataBundle.message("admin.user.kind.$v") else v } })
    privilegeModel.set(emptyList())
  }

  private fun loadPrivileges() {
    val account = selectedAccount() ?: return privilegeModel.set(emptyList())
    background({ it.privileges(account) }) { rows -> privilegeModel.set(rows.rows.map { listOf(it.joinToString(": ")) }) }
  }

  private fun createUser() {
    val dialog = CreateUserDialog(project, dialect)
    if (!dialog.showAndGet()) return
    val account = dialog.account
    val preview = AdminSql.createUserSql(dialect, account, dialog.secret, dialog.canLogin, masked = true)
    val sql = AdminSql.createUserSql(dialect, account, dialog.secret, dialog.canLogin)
    change(DataBundle.message("admin.user.create"), preview, listOf(sql)) { loadUsers() }
  }

  private fun grant(revoke: Boolean) {
    val account = selectedAccount() ?: return
    background({ it.schemas() }) { schemas ->
      val dialog = GrantDialog(project, account, schemas, schemas.firstOrNull()?.name, revoke)
      if (!dialog.showAndGet()) return@background
      val statements = AdminSql.grantSql(dialect, dialog.privileges, dialog.schemaName, dialog.tableName, account, revoke)
      change(DataBundle.message(if (revoke) "admin.revoke" else "admin.grant"), statements.joinToString(";\n") + ";", statements) { loadPrivileges() }
    }
  }

  private fun dropUser() {
    val account = selectedAccount() ?: return
    val sql = AdminSql.dropUserSql(dialect, account)
    val question = DataBundle.message("admin.user.drop.confirm", account.toString(), sql)
    if (Messages.showYesNoDialog(project, question, DataBundle.message("admin.user.drop"), Messages.getWarningIcon()) != Messages.YES) return
    if (!ConnectionDecor.allowWrite(project, file.connectionId, confirmed = true)) return
    background({ it.run(listOf(sql)) }) { loadUsers() }
  }

  /** Shows [preview] and runs [statements] after OK and the write check. */
  private fun change(title: String, preview: String, statements: List<String>, done: () -> Unit) {
    if (!SqlPreviewDialog(project, title, preview).showAndGet()) return
    if (!ConnectionDecor.allowWrite(project, file.connectionId, confirmed = true)) return
    background({ it.run(statements) }) { done() }
  }

  // Health

  private fun healthPanel(): JComponent {
    val bar = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
      add(toolbar(action("admin.refresh", AllIcons.Actions.Refresh) { loadHealth() }, target = this))
      add(JBLabel(DataBundle.message("admin.health.long.seconds")))
      add(longSeconds)
    }
    val lower = JBSplitter(true, 0.6f).apply {
      firstComponent = titled(DataBundle.message("admin.health.long"), AdminTableModel.table(longModel))
      secondComponent = titled(DataBundle.message("admin.health.replication"), AdminTableModel.table(replicaModel))
    }
    return JPanel(BorderLayout()).apply {
      add(bar, BorderLayout.NORTH)
      add(JBSplitter(false, 0.35f).apply {
        firstComponent = JBScrollPane(AdminTableModel.table(metricModel))
        secondComponent = lower
      }, BorderLayout.CENTER)
    }
  }

  private fun titled(title: String, table: JBTable): JComponent = JPanel(BorderLayout()).apply {
    add(JBLabel(title).apply { border = JBUI.Borders.empty(2, 4) }, BorderLayout.NORTH)
    add(JBScrollPane(table), BorderLayout.CENTER)
  }

  private fun loadHealth() {
    val seconds = (longSeconds.value as Number).toInt()
    background({ it.health(seconds) }) { health ->
      val now = System.currentTimeMillis()
      val rate = transactionRate(lastTransactions, lastMillis, health.transactions, now)
      lastTransactions = health.transactions
      lastMillis = now
      val rows = health.metrics.map { listOf(DataBundle.message("admin.health.${it.key}"), metricValue(it)) } +
                 listOf(listOf(DataBundle.message("admin.health.rate"), rate?.let { "%.1f".format(it) } ?: DataBundle.message("admin.health.rate.wait")))
      metricModel.set(rows)
      longModel.set(health.longQueries.rows)
      replicaModel.set(health.replication.rows)
    }
  }

  private fun metricValue(metric: HealthMetric): String = when (metric.key) {
    "uptime" -> metric.value.toLongOrNull()?.let { StringUtil.formatDuration(it * 1000) } ?: metric.value
    "size" -> metric.value.toLongOrNull()?.let { StringUtil.formatFileSize(it) } ?: metric.value
    "cache" -> if (metric.value.isEmpty()) "" else metric.value + " %"
    "role" -> DataBundle.message("admin.health.role.${metric.value}")
    else -> metric.value
  }

  // Maintenance

  private fun maintenancePanel(): JComponent {
    schemaBox.addActionListener { loadTables() }
    runButton.addActionListener { runMaintenance() }
    val bar = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
      border = JBUI.Borders.empty(4)
      add(JBLabel(DataBundle.message("admin.grant.schema")))
      add(schemaBox)
      add(JBLabel(DataBundle.message("admin.maintenance.operation")))
      add(operationBox)
      add(runButton)
    }
    return JPanel(BorderLayout()).apply {
      add(bar, BorderLayout.NORTH)
      add(JBSplitter(false, 0.3f).apply {
        firstComponent = JBScrollPane(tableList)
        secondComponent = JBScrollPane(output)
      }, BorderLayout.CENTER)
    }
  }

  private fun loadSchemas() = background({ it.schemas() }) { schemas ->
    schemaBox.removeAllItems()
    schemas.forEach(schemaBox::addItem)
  }

  private fun loadTables() {
    val schema = schemaBox.item ?: return
    background({ it.tables(schema) }) { tableModel.replaceAll(it) }
  }

  /** Runs the operation on each selected table, one after the other, and shows the output. */
  private fun runMaintenance() {
    val schema = schemaBox.item ?: return
    val operation = operationBox.item ?: return
    val tables = tableList.selectedValuesList
    if (tables.isEmpty()) {
      Messages.showInfoMessage(project, DataBundle.message("admin.maintenance.select"), DataBundle.message("admin.maintenance"))
      return
    }
    if (operation.writes && !ConnectionDecor.allowWrite(project, file.connectionId)) return
    runButton.isEnabled = false
    output.text = ""
    background({ data ->
      tables.flatMap { table -> runCatching { data.maintain(operation, schema, table) }.getOrElse { e -> listOf("$table: ${e.message ?: e.javaClass.simpleName}") } }
    }) { lines ->
      runButton.isEnabled = true
      output.text = (lines + DataBundle.message("admin.maintenance.done", tables.size)).joinToString("\n")
    }
  }

  override fun getComponent(): JComponent = framed
  override fun getPreferredFocusedComponent(): JComponent = tabs
  override fun getName(): String = file.name
  override fun setState(state: FileEditorState) = Unit
  override fun isModified(): Boolean = false
  override fun isValid(): Boolean = true
  override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit
  override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit
  override fun getFile(): VirtualFile = file

  override fun dispose() {
    timer.stop()
  }

  private companion object {
    val REFRESH_SECONDS = listOf(0, 2, 5, 10, 30)
  }
}

/** The rows of a server table that the user does not change. A column in [numeric] sorts as numbers. */
class AdminTableModel(private val columns: List<String>, private val numeric: Set<Int> = emptySet()) : AbstractTableModel() {
  private val rows = ArrayList<List<String>>()

  fun set(list: List<List<String>>) {
    rows.clear()
    rows.addAll(list)
    fireTableDataChanged()
  }

  fun value(row: Int, column: Int): String = rows[row].getOrElse(column) { "" }

  override fun getRowCount() = rows.size
  override fun getColumnCount() = columns.size
  override fun getColumnName(column: Int) = columns[column]
  override fun getValueAt(row: Int, column: Int): Any {
    val value = value(row, column)
    return if (column in numeric) value.toLongOrNull() ?: 0L else value
  }

  override fun getColumnClass(column: Int): Class<*> = if (column in numeric) Long::class.javaObjectType else String::class.java

  companion object {
    fun table(model: AdminTableModel): JBTable = JBTable(model).apply {
      autoCreateRowSorter = true
      setShowGrid(false)
    }
  }
}
