package dev.restudio.data.ui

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
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBSplitter
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataSession
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataSessions
import dev.restudio.data.redis.RedisCommandLine
import dev.restudio.data.redis.RedisItem
import dev.restudio.data.redis.RedisKeyData
import dev.restudio.data.redis.RedisKeyInfo
import dev.restudio.data.redis.RedisSession
import dev.restudio.data.redis.inDatabase
import dev.restudio.data.value.ValueViewer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.beans.PropertyChangeListener
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent
import javax.swing.table.AbstractTableModel

/** One Redis key in an editor tab. It is not a file on disk. [db] is the database of the key; null is the database of the connection. */
class RedisKeyFile(val connectionId: String, val connectionName: String, val key: String, val db: Int? = null) :
  // The tab shows the last part of the name; the header of the editor shows the whole key.
  LightVirtualFile(key.substringAfterLast(':').ifEmpty { key }, PlainTextFileType.INSTANCE, "") {
  init {
    isWritable = false
  }

  override fun getPresentableName(): String = name

  override fun equals(other: Any?) = other is RedisKeyFile && other.connectionId == connectionId && other.key == key && other.db == db
  override fun hashCode() = (connectionId.hashCode() * 31 + key.hashCode()) * 31 + (db ?: -1)

  companion object {
    /** Opens the key in its tab, or selects the tab when it is open. */
    fun open(project: Project, connectionId: String, connectionName: String, key: String, db: Int? = null) {
      val manager = FileEditorManager.getInstance(project)
      val file = manager.openFiles.filterIsInstance<RedisKeyFile>().firstOrNull { it.connectionId == connectionId && it.key == key && it.db == db }
                 ?: RedisKeyFile(connectionId, connectionName, key, db)
      com.intellij.openapi.fileEditor.OpenFileDescriptor(project, file).navigate(true)
    }
  }
}

class RedisKeyEditorProvider : FileEditorProvider, DumbAware {
  override fun accept(project: Project, file: VirtualFile): Boolean = file is RedisKeyFile
  override fun createEditor(project: Project, file: VirtualFile): FileEditor = RedisKeyEditor(project, file as RedisKeyFile)
  override fun getEditorTypeId(): String = "restudio-redis-key"
  override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/**
 * The editor of one Redis key, like the key view of the Redis tools. The header shows the type, the TTL, the size, the
 * memory and the encoding. A string shows its value in a [ValueViewer]. A collection shows a table that loads in
 * pages, with a filter, and the [ValueViewer] shows the value of the selected row.
 */
class RedisKeyEditor(private val project: Project, private val file: RedisKeyFile) : UserDataHolderBase(), FileEditor {
  private val sessions = DataSessions.getInstance(project)
  // The header: the name and a type badge on the first line, the TTL link and the size on the second line.
  private val keyName = JBTextField().apply {
    isEditable = false
    border = JBUI.Borders.empty()
    isOpaque = false
    font = JBUI.Fonts.label().biggerOn(2f).asBold()
  }
  private val typeBadge = JBLabel().apply {
    isOpaque = true
    foreground = java.awt.Color.WHITE
    border = JBUI.Borders.empty(1, 6)
    font = JBUI.Fonts.smallFont().asBold()
  }
  private val ttlLink = ActionLink("") { setTtl() }
  private val details = SimpleColoredComponent()
  private val viewer = ValueViewer(project, this)
  private val model = ItemModel()
  private val table = JBTable(model).apply {
    setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
    emptyText.text = DataBundle.message("redis.editor.empty")
    putClientProperty("terminateEditOnFocusLost", true)
  }
  private val filter = SearchTextField(false).apply { textEditor.columns = 28 }
  private val more = ActionLink(DataBundle.message("redis.editor.more")) { loadPage(append = true) }
  private val count = JBLabel()
  private val body = JPanel(BorderLayout())
  private val component = JPanel(BorderLayout())
  /** The editor in the frame of the connection color. */
  private val framed = ConnectionDecor.frame(component, file.connectionId, this)
  private var info: RedisKeyInfo? = null
  private var next: String? = null

  /** True when the connection is read-only. The editor then shows the key and changes nothing. */
  private val readOnly: Boolean get() = DataConnections.getInstance().find(file.connectionId)?.readOnly == true

  /** True when the key is a string or a JSON document: its value shows in the viewer, without a table. */
  private val valueType: Boolean get() = info?.type in RedisKeyData.VALUE_TYPES

  init {
    val writable = { !readOnly }
    val actions = DefaultActionGroup(
      action("redis.editor.refresh", AllIcons.Actions.Refresh) { if (viewer.mayDiscard(file.key)) reload() }.withShortcut(DataShortcut.REFRESH, component),
      action("redis.editor.add", AllIcons.General.Add, writable, visible = { info != null && !valueType }) { addItem() }.withShortcut(DataShortcut.ADD, component),
      action("redis.editor.delete.items", AllIcons.General.Remove, { !readOnly && table.selectedRowCount > 0 && !table.isEditing }, visible = { info != null && !valueType }) { deleteItems() }.withShortcut(DataShortcut.DELETE, table),
      action("redis.key.rename", AllIcons.Actions.Edit, writable) { renameKey() },
      action("redis.key.ttl.action", AllIcons.Vcs.History, writable) { setTtl() },
      action("redis.editor.console", AllIcons.Debugger.Console) { openConsole() },
      action("redis.editor.delete.key", AllIcons.Actions.GC, writable) { deleteKey() },
    )
    val toolbar = ActionManager.getInstance().createActionToolbar("ReStudioRedisKey", actions, true)
    // A string key shows no table, so the toolbar targets the whole editor.
    toolbar.targetComponent = component
    val nameLine = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
      add(keyName)
      add(typeBadge)
    }
    val detailLine = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
      add(ttlLink)
      add(details)
    }
    val header = JPanel(java.awt.GridLayout(2, 1, 0, JBUI.scale(2))).apply {
      border = JBUI.Borders.empty(6, 4)
      add(nameLine)
      add(detailLine)
    }
    val top = JPanel(BorderLayout()).apply {
      add(header, BorderLayout.CENTER)
      add(toolbar.component, BorderLayout.EAST)
      border = JBUI.Borders.customLineBottom(JBUI.CurrentTheme.ToolWindow.borderColor())
    }
    component.add(top, BorderLayout.NORTH)
    component.add(body, BorderLayout.CENTER)
    table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showSelected() }
    filter.addDocumentListener(object : DocumentAdapter() {
      override fun textChanged(e: DocumentEvent) = loadPage(append = false)
    })
    component.onShortcut(DataShortcut.SUBMIT, { viewer.hasChanges }) { viewer.saveChanges() }
    table.filterShortcut { filter.textEditor }
    reload()
  }

  /** An action of the toolbar. [visible] hides an action that does not fit the type, for example "Add Item" for a string. */
  private fun action(key: String, icon: javax.swing.Icon, enabled: () -> Boolean = { true }, visible: () -> Boolean = { true }, run: () -> Unit) =
    object : DumbAwareAction(DataBundle.message(key), null, icon) {
      override fun getActionUpdateThread() = ActionUpdateThread.EDT
      override fun update(e: AnActionEvent) {
        e.presentation.isVisible = visible()
        // A shortcut also runs an action that is not visible.
        e.presentation.isEnabled = info != null && visible() && enabled()
      }
      override fun actionPerformed(e: AnActionEvent) = run()
    }

  /** Runs [block] with the key data in the background, then [done] on the EDT. An error shows in a dialog. */
  private fun <T> background(block: (RedisKeyData) -> T, done: (T) -> Unit = {}) {
    sessions.scope.launch {
      val result = runCatching { sessions.use(file.connectionId) { s: DataSession -> block(RedisKeyData(s.inDatabase(file.db), file.key)) } }
      withContext(Dispatchers.EDT) {
        result.onSuccess(done)
        result.onFailure { e -> Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, DataBundle.message("redis.key.error.title")) }
      }
    }
  }

  /**
   * Like [background], for a change of the key. A protected connection asks first, unless the action [confirmed] the
   * change already.
   */
  private fun <T> write(block: (RedisKeyData) -> T, confirmed: Boolean = false, done: (T) -> Unit = {}) {
    if (ConnectionDecor.allowWrite(project, file.connectionId, confirmed)) background(block, done)
  }

  /** Reads the header and the first page again. */
  private fun reload() {
    background({ data -> data.info().let { it to if (it.type in RedisKeyData.VALUE_TYPES) data.value(it.type) else null } }) { (newInfo, value) ->
      val typeChanged = info?.type != newInfo.type
      info = newInfo
      showHeader(newInfo)
      if (typeChanged) layoutBody(newInfo.type)
      if (newInfo.type in RedisKeyData.VALUE_TYPES) viewer.show(value, canEdit = !readOnly) else loadPage(append = false)
    }
  }

  private fun showHeader(i: RedisKeyInfo) {
    keyName.text = i.key
    keyName.toolTipText = i.key
    typeBadge.text = if (i.type == RedisSession.JSON_TYPE) "JSON" else i.type.uppercase()
    typeBadge.background = RedisTypeColors.of(i.type)
    val ttl = if (i.ttl < 0) DataBundle.message("redis.editor.no.expiry") else DataBundle.message("redis.editor.ttl.value", i.ttl)
    ttlLink.text = DataBundle.message("redis.editor.ttl", ttl)
    ttlLink.toolTipText = DataBundle.message("redis.key.ttl.action")
    details.clear()
    val size = if (i.type in RedisKeyData.VALUE_TYPES) DataBundle.message("redis.editor.bytes", i.size) else DataBundle.message("redis.editor.items", i.size)
    details.append(size, SimpleTextAttributes.GRAY_ATTRIBUTES)
    file.db?.let { details.append("   " + DataBundle.message("redis.editor.db", it), SimpleTextAttributes.GRAY_ATTRIBUTES) }
    if (readOnly) details.append("   " + DataBundle.message("redis.editor.readonly"), SimpleTextAttributes.GRAY_ITALIC_ATTRIBUTES)
    i.memory?.let { details.append("   " + DataBundle.message("redis.editor.memory", com.intellij.openapi.util.text.StringUtil.formatFileSize(it)), SimpleTextAttributes.GRAY_ATTRIBUTES) }
    i.encoding?.let { details.append("   " + DataBundle.message("redis.editor.encoding", it), SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES) }
  }

  private fun layoutBody(type: String) {
    body.removeAll()
    viewer.onSave = { bytes -> saveValue(bytes) }
    if (type in RedisKeyData.VALUE_TYPES) {
      body.add(viewer, BorderLayout.CENTER)
    }
    else {
      model.type = type
      val bar = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
        border = JBUI.Borders.empty(4)
        filter.textEditor.emptyText.text = DataBundle.message(if (type == "list" || type == "stream") "redis.editor.filter.loaded" else "redis.editor.filter")
        add(filter)
        add(count)
        add(more)
      }
      val top = JPanel(BorderLayout()).apply {
        add(bar, BorderLayout.NORTH)
        add(JBScrollPane(table), BorderLayout.CENTER)
      }
      body.add(JBSplitter(true, 0.55f).apply {
        firstComponent = top
        secondComponent = viewer
      }, BorderLayout.CENTER)
    }
    body.revalidate()
    body.repaint()
  }

  /** Loads the first page, or the next page after the loaded rows. The filter goes to the server with SCAN MATCH. */
  private fun loadPage(append: Boolean) {
    val type = info?.type ?: return
    if (type in RedisKeyData.VALUE_TYPES) return
    val text = filter.text.trim()
    val serverFilter = type == "hash" || type == "set" || type == "zset"
    val match = if (serverFilter && text.isNotEmpty()) "*${RedisPatterns.escape(text)}*" else null
    val cursor = if (append) next ?: return else "0"
    background({ data ->
      // A filtered SCAN can give empty pages. Read on until a row comes or the scan ends.
      var page = data.page(type, cursor, match)
      while (page.items.isEmpty() && page.next != null) page = data.page(type, page.next, match)
      page
    }) { page ->
      next = page.next
      val items = if (serverFilter || text.isEmpty()) page.items
                  else page.items.filter { it.id.orEmpty().contains(text, true) || String(it.value).contains(text, true) }
      if (append) model.add(items) else model.set(items)
      more.isVisible = next != null
      count.text = DataBundle.message("redis.editor.loaded", model.rowCount, info?.size ?: 0)
      if (!append) viewer.show(null, false)
    }
  }

  private fun showSelected() {
    val row = table.selectedRow
    val item = model.item(row) ?: return viewer.show(null, false)
    viewer.show(item.value, canEdit = info?.type != "stream" && !readOnly)
  }

  /** Saves the value of the string, or of the selected row. */
  private fun saveValue(bytes: ByteArray) {
    val type = info?.type ?: return
    val item = if (type in RedisKeyData.VALUE_TYPES) null else model.item(table.selectedRow) ?: return
    if (!ConnectionDecor.allowWrite(project, file.connectionId)) return viewer.saved(DataBundle.message("connection.write.cancelled"))
    sessions.scope.launch {
      val error = runCatching {
        sessions.use(file.connectionId) { s ->
          val data = RedisKeyData(s.inDatabase(file.db), file.key)
          when (type) {
            "string", RedisSession.JSON_TYPE -> data.setValue(type, bytes)
            "hash" -> data.hashSet(item!!.id!!, bytes)
            "list" -> data.listSet(item!!.id!!.toLong(), bytes)
            "set" -> data.setReplace(item!!.value, bytes)
            "zset" -> data.zsetReplace(item!!.value, bytes, item.score!!)
            else -> Unit
          }
        }
      }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
      withContext(Dispatchers.EDT) {
        viewer.saved(error)
        if (error == null && item != null) model.replace(item, item.copy(value = bytes))
      }
    }
  }

  /** Writes an edit of a table cell: a hash field name, a zset score. The value column changes in the viewer. */
  private fun editCell(item: RedisItem, column: Int, text: String) {
    val type = info?.type ?: return
    write({ data ->
      when {
        type == "hash" && column == 0 -> data.hashRenameField(item.id!!, text).let { item.copy(id = text) }
        type == "zset" && column == 1 -> data.zsetAdd(item.value, text).let { item.copy(score = text) }
        type == "list" && column == 1 || type == "hash" && column == 1 -> {
          if (type == "list") data.listSet(item.id!!.toLong(), text.toByteArray()) else data.hashSet(item.id!!, text.toByteArray())
          item.copy(value = text.toByteArray())
        }
        type == "set" || type == "zset" && column == 0 -> {
          if (type == "set") data.setReplace(item.value, text.toByteArray()) else data.zsetReplace(item.value, text.toByteArray(), item.score!!)
          item.copy(value = text.toByteArray())
        }
        else -> item
      }
    }) { changed: RedisItem -> model.replace(item, changed); showSelected() }
  }

  private fun addItem() {
    val type = info?.type ?: return
    val dialog = AddItemDialog(project, type)
    if (!dialog.showAndGet()) return
    write({ data ->
      val value = dialog.value.toByteArray()
      when (type) {
        "hash" -> data.hashSet(dialog.name, value)
        "list" -> data.listPush(value, dialog.head)
        "set" -> data.setAdd(value)
        "zset" -> data.zsetAdd(value, dialog.name)
        "stream" -> data.streamAdd(dialog.value.lines().filter { it.isNotBlank() }.map { line ->
          require('=' in line) { DataBundle.message("redis.key.error.pair", line) }
          line.substringBefore('=').trim() to line.substringAfter('=').trim().toByteArray()
        })
        else -> Unit
      }
    }) { reload() }
  }

  private fun deleteItems() {
    val type = info?.type ?: return
    val items: List<RedisItem> = table.selectedRows.map { table.convertRowIndexToModel(it) }.mapNotNull { model.item(it) }
    if (items.isEmpty()) return
    if (Messages.showYesNoDialog(project, DataBundle.message("redis.editor.delete.items.confirm", items.size, file.key),
                                 DataBundle.message("redis.editor.delete.items"), Messages.getWarningIcon()) != Messages.YES) return
    write({ data ->
      // A list deletes from the end, so the indexes of the other rows stay right.
      for (item in items.sortedByDescending { it.id?.toLongOrNull() ?: 0 }) when (type) {
        "hash" -> data.hashDelete(item.id!!)
        "list" -> data.listDelete(item.id!!.toLong())
        "set" -> data.setRemove(item.value)
        "zset" -> data.zsetRemove(item.value)
        "stream" -> data.streamDelete(item.id!!)
      }
    }, confirmed = true) { reload() }
  }

  private fun renameKey() {
    val newName = Messages.showInputDialog(project, DataBundle.message("redis.key.rename.prompt", file.key), DataBundle.message("redis.key.rename.title"), null, file.key, null)
      ?.trim()?.takeIf { it.isNotEmpty() && it != file.key } ?: return
    write({ data -> data.rename(newName) }) {
      val manager = FileEditorManager.getInstance(project)
      manager.closeFile(file)
      RedisKeyFile.open(project, file.connectionId, file.connectionName, newName, file.db)
    }
  }

  private fun setTtl() {
    val current = info?.ttl?.takeIf { it > 0 }?.toString().orEmpty()
    val text = Messages.showInputDialog(project, DataBundle.message("redis.key.ttl.prompt", file.key), DataBundle.message("redis.key.ttl.title"), null, current, null)
      ?.trim() ?: return
    val ttl = if (text.isEmpty()) null else text.toLongOrNull()?.takeIf { it > 0 }
    if (text.isNotEmpty() && ttl == null) {
      Messages.showErrorDialog(project, DataBundle.message("redis.key.error.ttl"), DataBundle.message("redis.key.error.title"))
      return
    }
    write({ data -> data.ttl(ttl) }) { reload() }
  }

  private fun deleteKey() {
    if (Messages.showYesNoDialog(project, DataBundle.message("redis.key.delete.one", file.key), DataBundle.message("redis.editor.delete.key"),
                                 Messages.getWarningIcon()) != Messages.YES) return
    write({ data -> data.delete() }, confirmed = true) { FileEditorManager.getInstance(project).closeFile(file) }
  }

  private fun openConsole() {
    val type = info?.type ?: return
    val query = when (type) {
      "string" -> "GET"
      "hash" -> "HGETALL"
      "list" -> "LRANGE"
      "set" -> "SMEMBERS"
      "zset" -> "ZRANGE"
      RedisSession.JSON_TYPE -> "JSON.GET"
      else -> "XRANGE"
    }
    val args = when (type) {
      "list" -> " 0 99"
      "zset" -> " 0 99 WITHSCORES"
      "stream" -> " - + COUNT 100"
      else -> ""
    }
    // The console starts in the database of the connection, so a key of another database needs a SELECT first.
    val select = file.db?.let { "SELECT $it\n" }.orEmpty()
    sessions.scope.launch(Dispatchers.EDT) {
      DataConsoleEditor.open(project, file.connectionId, file.connectionName, "redis", "$select$query ${RedisCommandLine.quote(file.key)}$args")
    }
  }

  /** The rows of a collection. The columns depend on the type. */
  private inner class ItemModel : AbstractTableModel() {
    var type = "hash"
    private val items = ArrayList<RedisItem>()

    fun set(list: List<RedisItem>) {
      items.clear()
      items += list
      fireTableDataChanged()
    }

    fun add(list: List<RedisItem>) {
      val start = items.size
      items += list
      if (list.isNotEmpty()) fireTableRowsInserted(start, items.size - 1)
    }

    fun replace(old: RedisItem, new: RedisItem) {
      val i = items.indexOf(old).takeIf { it >= 0 } ?: return
      items[i] = new
      fireTableRowsUpdated(i, i)
    }

    fun item(row: Int): RedisItem? = items.getOrNull(row)

    override fun getRowCount() = items.size

    override fun getColumnCount() = if (type == "set") 1 else 2

    override fun getColumnName(column: Int): String = DataBundle.message(
      when (type) {
        "hash" -> if (column == 0) "redis.column.field" else "redis.column.value"
        "list" -> if (column == 0) "redis.column.index" else "redis.column.value"
        "zset" -> if (column == 0) "redis.column.member" else "redis.column.score"
        "stream" -> if (column == 0) "redis.column.id" else "redis.column.fields"
        else -> "redis.column.member"
      })

    override fun getValueAt(row: Int, column: Int): Any {
      val item = items[row]
      val value = preview(item.value)
      return when (type) {
        "hash", "list", "stream" -> if (column == 0) item.id.orEmpty() else value
        "zset" -> if (column == 0) value else item.score.orEmpty()
        else -> value
      }
    }

    // The index of a list and the ID of a stream do not change. A long value changes in the viewer.
    override fun isCellEditable(row: Int, column: Int) = !readOnly && when (type) {
      "list" -> column == 1
      "stream" -> false
      else -> true
    }

    override fun setValueAt(value: Any?, row: Int, column: Int) {
      val text = value?.toString() ?: return
      val item = items[row]
      if (text == getValueAt(row, column)) return
      editCell(item, column, text)
    }

    /** One line of the value for the table. A binary value shows as hex. */
    private fun preview(bytes: ByteArray): String {
      val text = dev.restudio.data.value.ValueFormats.utf8(bytes) ?: dev.restudio.data.value.ValueFormats.hex(bytes.copyOf(minOf(bytes.size, 64)))
      val line = text.replace('\n', ' ')
      return if (line.length > 300) line.take(299) + "…" else line
    }
  }

  override fun getComponent(): JComponent = framed
  override fun getPreferredFocusedComponent(): JComponent = table
  override fun getName(): String = file.key
  override fun setState(state: FileEditorState) = Unit
  override fun isModified(): Boolean = false
  override fun isValid(): Boolean = true
  override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit
  override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit
  override fun getFile(): VirtualFile = file
  override fun dispose() = Unit
}

/** Escapes the glob characters of a text, so SCAN MATCH finds the text as it is. */
object RedisPatterns {
  fun escape(text: String) = text.replace(Regex("""[\\*?\[\]]""")) { "\\" + it.value }
}

/** Asks for a new item of a collection. [name] is the hash field or the zset score; [value] the value or the member. */
private class AddItemDialog(project: Project, private val type: String) : DialogWrapper(project) {
  private val nameField = JBTextField()
  private val valueArea = JBTextArea(10, 50)
  private val headBox = javax.swing.JCheckBox(DataBundle.message("redis.editor.add.head"))

  val name: String get() = nameField.text.trim()
  val value: String get() = valueArea.text
  val head: Boolean get() = headBox.isSelected

  init {
    title = DataBundle.message("redis.editor.add.title", type.replaceFirstChar { it.uppercase() })
    init()
  }

  override fun createCenterPanel(): JComponent = panel {
    when (type) {
      "hash" -> row(DataBundle.message("redis.column.field") + ":") { cell(nameField).align(AlignX.FILL).focused() }
      "zset" -> row(DataBundle.message("redis.column.score") + ":") { cell(nameField).align(AlignX.FILL).focused() }
      else -> Unit
    }
    val label = if (type == "stream") DataBundle.message("redis.key.value.stream") else DataBundle.message(if (type == "hash" || type == "list") "redis.column.value" else "redis.column.member") + ":"
    row(label) {}
    row { cell(JBScrollPane(valueArea).apply { border = JBUI.Borders.customLine(JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground()) }).align(AlignX.FILL) }
    if (type == "list") row { cell(headBox) }
  }

  override fun doValidate() = when {
    (type == "hash" || type == "zset") && name.isEmpty() -> com.intellij.openapi.ui.ValidationInfo(DataBundle.message("redis.key.error.name"), nameField)
    type == "zset" && name.toDoubleOrNull() == null -> com.intellij.openapi.ui.ValidationInfo(DataBundle.message("redis.key.error.score", name), nameField)
    else -> null
  }
}
