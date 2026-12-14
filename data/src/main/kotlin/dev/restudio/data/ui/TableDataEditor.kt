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
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.QueryResult
import dev.restudio.data.grid.DataGrid
import dev.restudio.data.grid.DetailPanel
import dev.restudio.data.grid.FilterHistory
import dev.restudio.data.grid.GridFiles
import dev.restudio.data.grid.TransactionActions
import dev.restudio.data.grid.VirtualKeys
import dev.restudio.data.log.QueryLog
import dev.restudio.data.model.DataSessions
import dev.restudio.data.model.Transactions
import dev.restudio.data.value.ValueViewer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.beans.PropertyChangeListener
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent
import javax.swing.JPanel

/** The rows of one table or view in an editor tab. It is not a file on disk. */
class TableDataFile(val connectionId: String, val connectionName: String, val node: DataNode) :
  LightVirtualFile(node.name, PlainTextFileType.INSTANCE, "") {
  init {
    isWritable = false
  }

  /** The WHERE text of the first load, for example from a foreign key navigation. */
  var initialWhere: String = ""

  override fun equals(other: Any?) = other is TableDataFile && other.connectionId == connectionId && other.node.path == node.path
  override fun hashCode() = connectionId.hashCode() * 31 + node.path.hashCode()

  companion object {
    /** Opens the data editor of [node]. A [where] filters the rows; an open editor of the node gets the filter. */
    fun open(project: Project, connectionId: String, connectionName: String, node: DataNode, where: String? = null) {
      val manager = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project)
      val open = manager.openFiles.filterIsInstance<TableDataFile>().firstOrNull { it.connectionId == connectionId && it.node.path == node.path }
      val file = open ?: TableDataFile(connectionId, connectionName, node).also { it.initialWhere = where.orEmpty() }
      OpenFileDescriptor(project, file).navigate(true)
      if (open != null && where != null) manager.getEditors(open).filterIsInstance<TableDataEditor>().forEach { it.filter(where) }
    }
  }
}

class TableDataEditorProvider : FileEditorProvider, DumbAware {
  override fun accept(project: Project, file: VirtualFile): Boolean = file is TableDataFile
  override fun createEditor(project: Project, file: VirtualFile): FileEditor = TableDataEditor(project, file as TableDataFile)
  override fun getEditorTypeId(): String = "restudio-table-data"
  override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/**
 * The data editor of one table, like the data editor of DataGrip: a WHERE and an ORDER BY box, pages of rows with the
 * total count, new rows, deleted rows and changed cells that go to the database on Submit, and a value panel for the
 * selected cell.
 */
class TableDataEditor(private val project: Project, private val file: TableDataFile) : UserDataHolderBase(), FileEditor {
  private val sessions = DataSessions.getInstance(project)
  private val model = ResultTableModel()
  private val table = JBTable(model).apply {
    autoResizeMode = JBTable.AUTO_RESIZE_OFF
    setDefaultRenderer(Any::class.java, ResultCellRenderer(this@TableDataEditor.model))
    setDefaultEditor(Any::class.java, TypedCellEditor(project, this@TableDataEditor.model))
    putClientProperty("terminateEditOnFocusLost", true)
    emptyText.text = DataBundle.message("data.editor.loading")
  }
  private val where = JBTextField(30).apply {
    emptyText.text = DataBundle.message("data.editor.where.hint")
    text = file.initialWhere
  }
  private val orderBy = JBTextField(20).apply { emptyText.text = DataBundle.message("data.editor.order.hint") }
  private val whereLabel = JBLabel("WHERE")
  private val orderLabel = JBLabel("ORDER BY")
  private val pageSize = ComboBox(DefaultComboBoxModel(arrayOf(100, 200, 500)))
  private val pageLabel = JBLabel()
  private val previous = ActionLink("‹") { page(-1) }
  private val next = ActionLink("›") { page(+1) }
  private val status = JBLabel().apply { border = JBUI.Borders.empty(2, 8) }
  private val viewer = ValueViewer(project, this)
  private val splitter = JBSplitter(false, 0.7f)
  private val errorBanner = com.intellij.ui.EditorNotificationPanel(com.intellij.ui.EditorNotificationPanel.Status.Error)
  private val content = JPanel(BorderLayout())
  /** The content in the frame of the connection color. */
  private val component = ConnectionDecor.frame(content, file.connectionId, this)
  private var offset = 0L
  private var total: Long? = null
  private var loadedWhere = ""
  private var loadedOrder = ""

  /** The number of the last load. A result of an older load comes too late and is ignored. */
  private var loadNumber = 0

  /** The shared features of the result table: undo, filters, foreign keys, columns, row tools. */
  internal val grid = DataGrid(project, file.connectionId, table, model, object : DataGrid.Host {
    override val node: DataNode get() = file.node
    override val serverFilter = object : DataGrid.ServerFilter {
      override var where: String
        get() = this@TableDataEditor.where.text
        set(value) = filter(value)
      override var orderBy: String
        get() = this@TableDataEditor.orderBy.text
        set(value) {
          this@TableDataEditor.orderBy.text = value
          offset = 0
          load()
        }
      override val loadedOrderBy: String get() = loadedOrder
    }

    override fun reload() = load()
  })

  /** The rows of other tables that point to the selected row. The toolbar toggle shows it under the table. */
  internal val detail = DetailPanel(project, file.connectionId, grid)
  private val detailSplitter = JBSplitter(true, 0.65f)

  init {
    val actions = DefaultActionGroup(
      action("data.editor.refresh", AllIcons.Actions.Refresh) { refresh() }.withShortcut(DataShortcut.REFRESH, content),
      action("data.editor.add.row", AllIcons.General.Add, { model.canInsert }) { addRow() }.withShortcut(DataShortcut.ADD, content),
      action("data.editor.delete.rows", AllIcons.General.Remove, { model.isEditable && table.selectedRowCount > 0 && !table.isEditing }) {
        model.toggleDelete(table.selectedRows.map(table::convertRowIndexToModel).toIntArray())
      }.withShortcut(DataShortcut.DELETE, table),
      action("action.revert", AllIcons.Actions.Rollback, { model.hasChanges }) { model.revert() }.withShortcut(DataShortcut.REVERT, content),
      action("action.submit", AllIcons.Actions.Commit, { model.hasChanges || table.isEditing || viewer.hasChanges }) { if (viewer.saveChanges()) submit() }.withShortcut(DataShortcut.SUBMIT, content),
    )
    table.filterShortcut { where }
    actions.addSeparator()
    grid.toolbarActions().forEach(actions::add)
    actions.add(object : com.intellij.openapi.actionSystem.ToggleAction(DataBundle.message("grid.detail"), null, AllIcons.Actions.SplitHorizontally),
                         com.intellij.openapi.project.DumbAware {
      override fun getActionUpdateThread() = ActionUpdateThread.EDT
      override fun isSelected(e: AnActionEvent) = detailSplitter.secondComponent != null
      override fun setSelected(e: AnActionEvent, state: Boolean) {
        detailSplitter.secondComponent = if (state) detail else null
        if (state) detail.refresh()
      }
    })
    actions.add(action("data.editor.filters.recent", AllIcons.Actions.SearchWithHistory, { FilterHistory.get(file.connectionId, file.node).isNotEmpty() }) {
      showRecentFilters()
    })
    actions.add(action("action.export", AllIcons.ToolbarDecorator.Export, { model.table != null }) {
      model.table?.let { GridFiles.export(project, it, grid.style, it.editTarget?.handle?.get("qualified")) }
    })
    actions.add(action("import.action", AllIcons.ToolbarDecorator.Import, { model.canInsert }) { import() })
    actions.addSeparator()
    actions.add(object : com.intellij.openapi.actionSystem.ToggleAction(DataBundle.message("data.editor.value.panel"), null, AllIcons.Actions.PreviewDetails), com.intellij.openapi.project.DumbAware {
      override fun getActionUpdateThread() = ActionUpdateThread.EDT
      override fun isSelected(e: AnActionEvent) = splitter.secondComponent != null
      override fun setSelected(e: AnActionEvent, state: Boolean) {
        splitter.secondComponent = if (state) viewer else null
        if (state) showCell()
      }
    })
    val toolbar = ActionManager.getInstance().createActionToolbar("ReStudioTableData", actions, true)
    toolbar.targetComponent = table
    // Row 1: the actions on the left, the pages on the right. Row 2: WHERE and ORDER BY share the width.
    // In a narrow editor, the pages get their own row.
    val firstRow = WrapRow(toolbar.component, WrapRow.paging(grid.search, emptyList(), listOf(previous, pageLabel, next, pageSize)))
    // Like DataGrip: WHERE and ORDER BY are one thin row of fields without a box, below a line.
    val filters = WrapRow(WrapRow.compact(whereLabel, where), WrapRow.compact(orderLabel, orderBy, separator = true), share = 0.6,
                          wrapBelow = JBUI.scale(420)).apply {
      border = JBUI.Borders.customLineTop(JBUI.CurrentTheme.ToolWindow.borderColor())
    }
    val top = JPanel(BorderLayout()).apply {
      add(firstRow, BorderLayout.NORTH)
      add(filters, BorderLayout.CENTER)
    }
    val north = JPanel(BorderLayout()).apply {
      add(top, BorderLayout.NORTH)
      add(errorBanner, BorderLayout.SOUTH)
      border = JBUI.Borders.customLineBottom(JBUI.CurrentTheme.ToolWindow.borderColor())
    }
    errorBanner.isVisible = false
    // The value panel is closed at first, so the table has the whole width. The toolbar toggle opens it.
    // The row numbers on the left continue on the next pages.
    splitter.firstComponent = JBScrollPane(table).apply { setRowHeaderView(RowNumbers(table) { offset }) }
    content.add(north, BorderLayout.NORTH)
    detailSplitter.firstComponent = splitter
    content.add(detailSplitter, BorderLayout.CENTER)
    content.add(JPanel(BorderLayout()).apply {
      add(status, BorderLayout.WEST)
      add(grid.aggregates, BorderLayout.EAST)
    }, BorderLayout.SOUTH)
    // Enter in a filter box runs the query from the first page.
    where.addActionListener { offset = 0; load() }
    orderBy.addActionListener { offset = 0; load() }
    pageSize.addActionListener { offset = 0; load() }
    table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showCell() }
    table.columnModel.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showCell() }
    viewer.onSave = { bytes -> saveCell(String(bytes, Charsets.UTF_8)) }
    load()
  }

  private fun action(key: String, icon: javax.swing.Icon, enabled: () -> Boolean = { true }, run: () -> Unit) =
    object : DumbAwareAction(DataBundle.message(key), null, icon) {
      override fun getActionUpdateThread() = ActionUpdateThread.EDT
      override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = enabled()
      }
      override fun actionPerformed(e: AnActionEvent) = run()
    }

  private val limit: Int get() = pageSize.item ?: 100

  /** Reads the current page and, in the same call, the row count. Unsaved changes are lost, so the user confirms. */
  private fun load() {
    if (model.hasChanges && Messages.showYesNoDialog(project, DataBundle.message("data.editor.discard"), file.node.name, null) != Messages.YES) return
    val whereText = where.text
    val orderText = orderBy.text
    // A new filter or order starts at the first page, also from Refresh.
    if (whereText != loadedWhere || orderText != loadedOrder) offset = 0
    loadedWhere = whereText
    loadedOrder = orderText
    // The arrows of the column header show the order of the loaded rows.
    table.tableHeader?.repaint()
    val start = System.nanoTime()
    val number = ++loadNumber
    status.foreground = JBColor.GRAY
    status.text = DataBundle.message("data.editor.loading")
    sessions.scope.launch {
      val result = runCatching {
        sessions.use(file.connectionId) { session ->
          val query = session.pageQuery(file.node, whereText, orderText, limit, offset) ?: error(DataBundle.message("data.editor.unsupported"))
          val started = System.currentTimeMillis()
          val executed = runCatching { session.execute(query) }
          // The query log shows the query of each page with its time, like the log of DataGrip.
          QueryLog.getInstance(project).statement(file.connectionId, file.node.name, query, started, System.currentTimeMillis() - started,
                                                  executed.getOrNull(), executed.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName },
                                                  firstRow = offset + 1)
          val result = executed.getOrThrow() as? QueryResult.Table ?: error(DataBundle.message("data.editor.no.rows"))
          val key = VirtualKeys.get(file.connectionId, file.node)
          val rows = if (result.editTarget != null || key.isEmpty()) result
          else result.copy(editTarget = session.editTarget(file.node, result.columns, key))
          // A count can be slow or fail on a view; the rows still show.
          val count = runCatching {
            (session.execute(session.countQuery(file.node, whereText)!!) as QueryResult.Table).rows.single().single()?.toLong()
          }.getOrNull()
          rows to count
        }
      }
      withContext(Dispatchers.EDT) {
        // A new filter, order or page started another load. Its result is the one to show.
        if (number != loadNumber) return@withContext
        result.onSuccess { (rows, count) ->
          showError(null)
          FilterHistory.add(file.connectionId, file.node, whereText)
          model.set(rows)
          TableColumns.fit(table)
          total = count
          table.emptyText.text = DataBundle.message("console.no.result")
          showPage(rows.rows.size)
          status.text = DataBundle.message("data.editor.status", (System.nanoTime() - start) / 1_000_000) +
                        if (rows.editTarget == null) "  " + DataBundle.message("data.editor.readonly.key") else ""
          viewer.show(null, false)
        }
        result.onFailure { e ->
          // The old rows go away, so nobody reads them as the result of the new filter.
          model.set(null)
          total = null
          pageLabel.text = ""
          previous.isEnabled = false
          next.isEnabled = false
          showError(e.message ?: e.javaClass.simpleName)
          status.text = ""
        }
      }
    }
  }

  /** The user asks for the rows again. A text in an open cell is a change too. */
  private fun refresh() {
    table.finishEditing()
    if (viewer.mayDiscard(file.node.name)) load()
  }

  private fun showPage(size: Int) {
    val from = if (size == 0) 0 else offset + 1
    val to = offset + size
    pageLabel.text = total?.let { DataBundle.message("data.editor.page.total", from, to, it) } ?: DataBundle.message("data.editor.page", from, to)
    previous.isEnabled = offset > 0
    next.isEnabled = total?.let { to < it } ?: (size == limit)
  }

  private fun page(direction: Int) {
    offset = (offset + direction * limit).coerceAtLeast(0)
    load()
  }

  private fun addRow() {
    table.finishEditing()
    val row = table.convertRowIndexToView(model.addRow())
    // A filter of the grid can hide the new row.
    if (row < 0) return
    // The new row is selected and shown. Editing starts when the user types or double-clicks a cell.
    table.changeSelection(row, 0, false, false)
    table.scrollRectToVisible(table.getCellRect(row, 0, true))
  }

  internal fun submit() {
    table.finishEditing()
    if (!model.hasChanges) return
    val target = model.table?.editTarget ?: return
    if (!CellErrors.check(project, table, model)) return
    val edits = model.edits()
    if (!ConnectionDecor.allowWrite(project, file.connectionId)) return
    sessions.scope.launch {
      val result = runCatching { sessions.use(file.connectionId) { it.applyEdits(target, edits) } }
      if (result.isSuccess) Transactions.getInstance(project).markWrite(file.connectionId)
      withContext(Dispatchers.EDT) {
        result.onSuccess {
          model.revert()
          load()
        }
        result.onFailure { e -> Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, DataBundle.message("edit.error.title")) }
      }
    }
  }

  /** Sets the WHERE text and reads the first page with it. */
  fun filter(text: String) {
    where.text = text
    offset = 0
    load()
  }

  private fun showRecentFilters() {
    val filters = FilterHistory.get(file.connectionId, file.node)
    com.intellij.openapi.ui.popup.JBPopupFactory.getInstance().createPopupChooserBuilder(filters)
      .setTitle(DataBundle.message("data.editor.filters.recent"))
      .setItemChosenCallback { filter(it) }
      .createPopup()
      .showUnderneathOf(where)
  }

  private fun import() {
    val target = model.table?.editTarget ?: return
    val columns = model.table?.columns.orEmpty()
    GridFiles.import(project, file.connectionId, target, columns) { count ->
      status.text = DataBundle.message("import.done", count)
      load()
    }
  }

  /** Shows [message] in the banner above the table and marks the filter boxes, or hides both for null. */
  private fun showError(message: String?) {
    errorBanner.text = message.orEmpty()
    errorBanner.isVisible = message != null
    val outline = if (message != null) "error" else null
    // The fields have no box, so the label of a field with an error turns red.
    whereLabel.foreground = if (message != null && where.text.isNotBlank()) JBColor.RED else JBColor.GRAY
    orderLabel.foreground = if (message != null && orderBy.text.isNotBlank()) JBColor.RED else JBColor.GRAY
    where.putClientProperty("JComponent.outline", outline.takeIf { where.text.isNotBlank() })
    orderBy.putClientProperty("JComponent.outline", outline.takeIf { orderBy.text.isNotBlank() })
    where.repaint()
    orderBy.repaint()
    table.emptyText.text = message?.let { DataBundle.message("data.editor.error.empty") } ?: DataBundle.message("console.no.result")
  }

  private fun showCell() {
    if (splitter.secondComponent == null) return
    val row = table.selectedRow
    val column = table.selectedColumn
    if (row < 0 || column < 0) return viewer.show(null, false)
    val modelRow = table.convertRowIndexToModel(row)
    val modelColumn = table.convertColumnIndexToModel(column)
    val value = model.getValueAt(modelRow, modelColumn) as String
    val text = value.takeUnless { it == ResultTableModel.NULL || it == ResultTableModel.DEFAULT }
    viewer.show(text?.toByteArray(Charsets.UTF_8) ?: ByteArray(0), model.isCellEditable(modelRow, modelColumn))
  }

  /** The value panel changes the cell. The change goes to the database on Submit, like a change in the table. */
  private fun saveCell(text: String) {
    val row = table.selectedRow
    val column = table.selectedColumn
    if (row < 0 || column < 0) return
    model.setValueAt(text, table.convertRowIndexToModel(row), table.convertColumnIndexToModel(column))
    viewer.saved(null)
  }

  /** The number of rows on the page and the page text, for the tests. */
  internal val loadedRows: Int get() = model.rowCount
  internal val pageText: String get() = pageLabel.text

  /** The name of the column of the selected cell, or null when no cell is selected. */
  fun selectedColumnName(): String? {
    val column = table.selectedColumn
    if (column < 0) return null
    return model.getColumnName(table.convertColumnIndexToModel(column)).ifEmpty { null }
  }

  override fun getComponent(): JComponent = component
  override fun getPreferredFocusedComponent(): JComponent = table
  override fun getName(): String = file.node.name
  override fun setState(state: FileEditorState) = Unit
  override fun isModified(): Boolean = model.hasChanges
  override fun isValid(): Boolean = true
  override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit
  override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit
  override fun getFile(): VirtualFile = file
  override fun dispose() = TransactionActions.editorClosed(project, file.connectionId)
}
