package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.FileEditor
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
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBSplitter
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataSession
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataConnector
import dev.restudio.data.model.DataPasswords
import dev.restudio.data.model.DataSessions
import dev.restudio.data.redis.RedisMessage
import dev.restudio.data.redis.RedisServerData
import dev.restudio.data.redis.RedisSubscriber
import dev.restudio.data.redis.redis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.beans.PropertyChangeListener
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.ConcurrentLinkedQueue
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.RowFilter
import javax.swing.SpinnerNumberModel
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableRowSorter

/** The server screens of one Redis connection in an editor tab. It is not a file on disk. */
class RedisServerFile(val connectionId: String, val connectionName: String) :
  LightVirtualFile(DataBundle.message("redis.server.tab", connectionName), PlainTextFileType.INSTANCE, "") {
  init {
    isWritable = false
  }

  override fun equals(other: Any?) = other is RedisServerFile && other.connectionId == connectionId
  override fun hashCode() = connectionId.hashCode()

  companion object {
    /** Opens the server tab of the connection, or selects it when it is open. */
    fun open(project: Project, connectionId: String, connectionName: String) {
      val open = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).openFiles
        .filterIsInstance<RedisServerFile>().firstOrNull { it.connectionId == connectionId }
      OpenFileDescriptor(project, open ?: RedisServerFile(connectionId, connectionName)).navigate(true)
    }
  }
}

class RedisServerEditorProvider : FileEditorProvider, DumbAware {
  override fun accept(project: Project, file: VirtualFile): Boolean = file is RedisServerFile
  override fun createEditor(project: Project, file: VirtualFile): FileEditor = RedisServerEditor(project, file as RedisServerFile)
  override fun getEditorTypeId(): String = "restudio-redis-server"
  override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/**
 * The server editor of a Redis connection. The tabs show the `INFO` summary, the slow log, the clients (with kill), the
 * memory of the keys, and Pub/Sub. Pub/Sub listens on a connection of its own, because `PSUBSCRIBE` blocks it.
 */
class RedisServerEditor(private val project: Project, private val file: RedisServerFile) : UserDataHolderBase(), FileEditor {
  private val sessions = DataSessions.getInstance(project)
  private val tabs = JBTabbedPane()
  private val framed = ConnectionDecor.frame(tabs, file.connectionId, this)

  private val readOnly: Boolean get() = DataConnections.getInstance().find(file.connectionId)?.readOnly == true

  // Info
  private val summaryModel = RowsModel(listOf(DataBundle.message("redis.server.column.name"), DataBundle.message("redis.server.column.value")))
  private val infoModel = RowsModel(listOf(
    DataBundle.message("redis.server.column.section"), DataBundle.message("redis.server.column.name"), DataBundle.message("redis.server.column.value"),
  ))
  private val infoTable = RowsModel.table(infoModel)
  private val infoFilter = SearchTextField(false)

  // Slow log
  private val slowModel = RowsModel(listOf("ID", DataBundle.message("redis.server.column.time"), DataBundle.message("redis.server.column.micros"),
                                           DataBundle.message("redis.server.column.command"), DataBundle.message("redis.server.column.client"),
                                           DataBundle.message("redis.server.column.client.name")))

  // Clients
  private val clientModel = RowsModel(RedisServerData.CLIENT_COLUMNS)
  private val clientTable = RowsModel.table(clientModel)

  // Memory
  private val sample = JSpinner(SpinnerNumberModel(10_000, 100, 1_000_000, 1_000))
  private val depth = ComboBox(arrayOf(1, 2, 3))
  private val memoryStatus = JBLabel()
  private val biggestModel = RowsModel(listOf(DataBundle.message("redis.server.column.key"), DataBundle.message("redis.server.column.type"),
                                              DataBundle.message("redis.server.column.memory")))
  private val prefixModel = RowsModel(listOf(DataBundle.message("redis.server.column.prefix"), DataBundle.message("redis.server.column.keys"),
                                             DataBundle.message("redis.server.column.memory")))
  private val biggestTable = RowsModel.table(biggestModel)

  // Pub/Sub
  private val patternField = JBTextField("*", 24)
  private val subscribeButton = JButton(DataBundle.message("redis.pubsub.subscribe"))
  private val pubsubStatus = JBLabel()
  private val messageModel = RowsModel(listOf(DataBundle.message("redis.server.column.time"), DataBundle.message("redis.pubsub.channel"),
                                              DataBundle.message("redis.pubsub.message")))
  private val channelField = JBTextField(20)
  private val messageField = JBTextField(40)
  private val publishButton = JButton(DataBundle.message("redis.pubsub.publish"))
  private val incoming = ConcurrentLinkedQueue<RedisMessage>()
  private var subscriber: RedisSubscriber? = null
  // The messages come on the thread of the subscriber. The timer moves them into the table on the EDT.
  private val drain = Timer(200) { drainMessages() }

  init {
    tabs.addTab(DataBundle.message("redis.server.info"), infoPanel())
    tabs.addTab(DataBundle.message("redis.server.slowlog"), tablePanel(RowsModel.table(slowModel)) { loadSlowlog() })
    tabs.addTab(DataBundle.message("redis.server.clients"), clientsPanel())
    tabs.addTab(DataBundle.message("redis.server.memory"), memoryPanel())
    tabs.addTab(DataBundle.message("redis.pubsub"), pubsubPanel())
    tabs.addChangeListener { loadSelected() }
    drain.start()
    loadSelected()
  }

  /** Loads the data of the selected tab. Memory and Pub/Sub start on a button. */
  private fun loadSelected() {
    when (tabs.selectedIndex) {
      0 -> loadInfo()
      1 -> loadSlowlog()
      2 -> loadClients()
    }
  }

  /** Runs [block] with the session in the background, then [done] on the EDT. An error shows in a dialog. */
  private fun <T> background(block: (DataSession) -> T, done: (T) -> Unit) {
    sessions.scope.launch {
      val result = runCatching { sessions.use(file.connectionId, block) }
      withContext(Dispatchers.EDT) {
        result.onSuccess(done)
        result.onFailure { e -> Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, DataBundle.message("redis.server.error")) }
      }
    }
  }

  private fun toolbar(place: String, vararg actions: DumbAwareAction, target: JComponent): JComponent =
    ActionManager.getInstance().createActionToolbar(place, DefaultActionGroup(*actions), true).also { it.targetComponent = target }.component

  private fun action(key: String, icon: javax.swing.Icon, enabled: () -> Boolean = { true }, run: () -> Unit) =
    object : DumbAwareAction(DataBundle.message(key), null, icon) {
      override fun getActionUpdateThread() = ActionUpdateThread.EDT
      override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = enabled()
      }
      override fun actionPerformed(e: AnActionEvent) = run()
    }

  private fun tablePanel(table: JBTable, refresh: () -> Unit): JComponent = JPanel(BorderLayout()).apply {
    add(toolbar("ReStudioRedisServer", action("redis.editor.refresh", AllIcons.Actions.Refresh, run = refresh).withShortcut(DataShortcut.REFRESH, table), target = table), BorderLayout.NORTH)
    add(JBScrollPane(table), BorderLayout.CENTER)
  }

  // Info

  private fun infoPanel(): JComponent {
    val sorter = TableRowSorter(infoModel)
    infoTable.rowSorter = sorter
    infoFilter.addDocumentListener(object : DocumentAdapter() {
      override fun textChanged(e: DocumentEvent) {
        val text = infoFilter.text.trim()
        sorter.rowFilter = if (text.isEmpty()) null else object : RowFilter<RowsModel, Int>() {
          override fun include(entry: Entry<out RowsModel, out Int>) = (0 until entry.valueCount).any { entry.getStringValue(it).contains(text, true) }
        }
      }
    })
    val top = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
      add(toolbar("ReStudioRedisServer", action("redis.editor.refresh", AllIcons.Actions.Refresh) { loadInfo() }.withShortcut(DataShortcut.REFRESH, infoTable), target = infoTable))
      add(infoFilter)
    }
    val all = JPanel(BorderLayout()).apply {
      add(top, BorderLayout.NORTH)
      add(JBScrollPane(infoTable), BorderLayout.CENTER)
    }
    return JBSplitter(false, 0.35f).apply {
      firstComponent = JBScrollPane(RowsModel.table(summaryModel))
      secondComponent = all
    }
  }

  private fun loadInfo() = background({ RedisServerData.info(it) }) { entries ->
    summaryModel.set(RedisServerData.summary(entries).map { (name, value) -> listOf(DataBundle.message("redis.server.summary.$name"), summaryValue(name, value)) })
    infoModel.set(entries.map { listOf(it.section, it.name, it.value) })
  }

  /** The uptime reads better as a duration. */
  private fun summaryValue(name: String, value: String): String =
    if (name == "uptime_in_seconds") value.toLongOrNull()?.let { StringUtil.formatDuration(it * 1000) } ?: value else value

  // Slow log

  private fun loadSlowlog() = background({ RedisServerData.slowlog(it) }) { entries ->
    val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
    slowModel.set(entries.map { listOf(it.id, format.format(Date(it.time * 1000)), it.micros, it.command, it.client, it.clientName) })
  }

  // Clients

  private fun clientsPanel(): JComponent = JPanel(BorderLayout()).apply {
    val kill = action("redis.server.kill", AllIcons.Actions.Cancel, { !readOnly && clientTable.selectedRowCount > 0 }) { killClients() }
    add(toolbar("ReStudioRedisServer", action("redis.editor.refresh", AllIcons.Actions.Refresh) { loadClients() }.withShortcut(DataShortcut.REFRESH, clientTable), kill, target = clientTable), BorderLayout.NORTH)
    add(JBScrollPane(clientTable), BorderLayout.CENTER)
  }

  private fun loadClients() = background({ RedisServerData.clients(it) }) { clients ->
    // Only the number columns hold numbers, so each column sorts with one kind of value.
    clientModel.set(clients.map { client ->
      RedisServerData.CLIENT_COLUMNS.map { column -> client[column].orEmpty().let { if (column in NUMBER_COLUMNS) it.toLongOrNull() ?: 0L else it } }
    })
  }

  /** Closes the connections of the selected clients, after a question. A read-only connection does not kill. */
  private fun killClients() {
    val ids = clientTable.selectedRows.map { clientTable.convertRowIndexToModel(it) }.map { clientModel.value(it, 0).toString() }
    if (ids.isEmpty()) return
    if (Messages.showYesNoDialog(project, DataBundle.message("redis.server.kill.confirm", ids.size, ids.joinToString()),
                                 DataBundle.message("redis.server.kill"), Messages.getWarningIcon()) != Messages.YES) return
    if (!ConnectionDecor.allowWrite(project, file.connectionId, confirmed = true)) return
    background({ session -> ids.count { RedisServerData.killClient(session, it) } }) { loadClients() }
  }

  // Memory

  private fun memoryPanel(): JComponent {
    val analyze = JButton(DataBundle.message("redis.server.memory.analyze")).apply { addActionListener { analyzeMemory() } }
    val bar = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
      border = JBUI.Borders.empty(4)
      add(JBLabel(DataBundle.message("redis.server.memory.sample")))
      add(sample)
      add(JBLabel(DataBundle.message("redis.server.memory.depth")))
      add(depth)
      add(analyze)
      add(memoryStatus)
    }
    // A double-click opens the key in the key editor.
    biggestTable.addMouseListener(object : MouseAdapter() {
      override fun mouseClicked(e: MouseEvent) {
        if (e.clickCount != 2) return
        val row = biggestTable.selectedRow.takeIf { it >= 0 }?.let(biggestTable::convertRowIndexToModel) ?: return
        RedisKeyFile.open(project, file.connectionId, file.connectionName, biggestModel.value(row, 0).toString())
      }
    })
    return JPanel(BorderLayout()).apply {
      add(bar, BorderLayout.NORTH)
      add(JBSplitter(false, 0.6f).apply {
        firstComponent = JBScrollPane(biggestTable)
        secondComponent = JBScrollPane(RowsModel.table(prefixModel))
      }, BorderLayout.CENTER)
    }
  }

  private fun analyzeMemory() {
    val size = (sample.value as Number).toInt()
    val level = depth.item ?: 1
    memoryStatus.text = DataBundle.message("redis.server.memory.running")
    sessions.scope.launch {
      val result = runCatching {
        sessions.use(file.connectionId) { session ->
          RedisServerData.memory(requireNotNull(session.redis()), size, top = 200, depth = level)
        }
      }
      withContext(Dispatchers.EDT) {
        result.onSuccess { report ->
          biggestModel.set(report.biggest.map { listOf(it.key, it.type, Bytes(it.memory)) })
          prefixModel.set(report.prefixes.map { listOf(it.prefix.ifEmpty { DataBundle.message("redis.server.memory.no.prefix") }, it.keys.toLong(), Bytes(it.memory)) })
          memoryStatus.text = DataBundle.message(if (report.complete) "redis.server.memory.done" else "redis.server.memory.sampled", report.scanned)
        }
        result.onFailure { e -> memoryStatus.text = e.message ?: e.javaClass.simpleName }
      }
    }
  }

  // Pub/Sub

  private fun pubsubPanel(): JComponent {
    subscribeButton.addActionListener { if (subscriber == null) subscribe() else unsubscribe() }
    publishButton.addActionListener { publish() }
    val top = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
      border = JBUI.Borders.empty(4)
      add(JBLabel(DataBundle.message("redis.pubsub.pattern")))
      add(patternField)
      add(subscribeButton)
      add(JButton(DataBundle.message("redis.pubsub.clear")).apply { addActionListener { messageModel.set(emptyList()) } })
      add(pubsubStatus)
    }
    val bottom = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
      border = JBUI.Borders.empty(4)
      add(JBLabel(DataBundle.message("redis.pubsub.channel") + ":"))
      add(channelField)
      add(JBLabel(DataBundle.message("redis.pubsub.message") + ":"))
      add(messageField)
      add(publishButton)
    }
    return JPanel(BorderLayout()).apply {
      add(top, BorderLayout.NORTH)
      add(JBScrollPane(RowsModel.table(messageModel)), BorderLayout.CENTER)
      add(bottom, BorderLayout.SOUTH)
    }
  }

  /** Opens a session of its own for the subscription and listens to the patterns of the field (split at spaces). */
  private fun subscribe() {
    val patterns = patternField.text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (patterns.isEmpty()) return
    val config = DataConnections.getInstance().find(file.connectionId) ?: return
    subscribeButton.isEnabled = false
    pubsubStatus.text = DataBundle.message("redis.pubsub.connecting")
    sessions.scope.launch {
      val result = runCatching {
        val session = DataConnector.connect(config, DataPasswords.get(config.id), DataPasswords.getSsh(config.id))
        val listener = RedisSubscriber(session, { incoming += it }) { error ->
          com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
            if (error != null) pubsubStatus.text = DataBundle.message("redis.pubsub.ended", error.message ?: error.javaClass.simpleName)
            ended()
          }
        }
        listener.start(patterns)
        if (!listener.awaitSubscribed(10_000)) {
          listener.stop()
          error(DataBundle.message("redis.pubsub.failed"))
        }
        listener
      }
      withContext(Dispatchers.EDT) {
        subscribeButton.isEnabled = true
        result.onSuccess { listener ->
          subscriber = listener
          subscribeButton.text = DataBundle.message("redis.pubsub.stop")
          pubsubStatus.text = DataBundle.message("redis.pubsub.listening", patterns.joinToString(" "))
        }
        result.onFailure { e -> pubsubStatus.text = e.message ?: e.javaClass.simpleName }
      }
    }
  }

  private fun unsubscribe() {
    val listener = subscriber ?: return
    subscriber = null
    subscribeButton.text = DataBundle.message("redis.pubsub.subscribe")
    pubsubStatus.text = ""
    sessions.scope.launch(Dispatchers.IO) { listener.stop() }
  }

  /** The subscription ended without [unsubscribe], for example when the server closed the connection. */
  private fun ended() {
    if (subscriber == null) return
    val listener = subscriber
    subscriber = null
    subscribeButton.text = DataBundle.message("redis.pubsub.subscribe")
    sessions.scope.launch(Dispatchers.IO) { listener?.stop() }
  }

  private fun drainMessages() {
    if (incoming.isEmpty()) return
    val format = SimpleDateFormat("HH:mm:ss.SSS")
    val rows = generateSequence { incoming.poll() }.map { listOf(format.format(Date(it.time)), it.channel, it.message) }.toList()
    messageModel.append(rows, MAX_MESSAGES)
  }

  private fun publish() {
    val channel = channelField.text.trim()
    if (channel.isEmpty()) return
    val message = messageField.text
    // A publish is a write: a read-only connection does not send it.
    if (!ConnectionDecor.allowWrite(project, file.connectionId)) return
    background({ RedisServerData.publish(it, channel, message) }) { count ->
      pubsubStatus.text = DataBundle.message("redis.pubsub.sent", count)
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
    drain.stop()
    val listener = subscriber ?: return
    subscriber = null
    // The stop waits for the thread, so it does not run on the EDT.
    com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread { listener.stop() }
  }

  private companion object {
    const val MAX_MESSAGES = 1000
    val NUMBER_COLUMNS = setOf("id", "age", "idle", "db")
  }
}

/** A byte count that sorts as a number and shows as a size, like `1.2 MB`. */
private data class Bytes(val value: Long) : Comparable<Bytes> {
  override fun compareTo(other: Bytes) = value.compareTo(other.value)
  override fun toString(): String = StringUtil.formatFileSize(value)
}

/** The rows of a table that the user does not change. A column of numbers sorts as numbers. */
private class RowsModel(private val columns: List<String>) : AbstractTableModel() {
  private val rows = ArrayList<List<Any>>()

  fun set(list: List<List<Any>>) {
    rows.clear()
    rows.addAll(list)
    fireTableDataChanged()
  }

  /** Adds [list] at the end and keeps at most [max] rows: the oldest rows go. */
  fun append(list: List<List<Any>>, max: Int) {
    rows.addAll(list)
    if (rows.size > max) rows.subList(0, rows.size - max).clear()
    fireTableDataChanged()
  }

  fun value(row: Int, column: Int): Any = rows[row][column]

  override fun getRowCount() = rows.size
  override fun getColumnCount() = columns.size
  override fun getColumnName(column: Int) = columns[column]
  override fun getValueAt(row: Int, column: Int): Any = rows[row].getOrElse(column) { "" }

  override fun getColumnClass(column: Int): Class<*> = when (rows.firstOrNull()?.getOrNull(column)) {
    is Long -> Long::class.javaObjectType
    is Bytes -> Bytes::class.java
    else -> String::class.java
  }

  companion object {
    fun table(model: RowsModel): JBTable = JBTable(model).apply {
      autoCreateRowSorter = true
      setShowGrid(false)
    }
  }
}
