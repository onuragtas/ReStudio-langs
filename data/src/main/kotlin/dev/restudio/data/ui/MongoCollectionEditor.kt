package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.api.NodeKind
import dev.restudio.data.grid.DataGrid
import dev.restudio.data.mongo.MongoCollectionData
import dev.restudio.data.mongo.MongoJson
import dev.restudio.data.mongo.MongoQuery
import dev.restudio.data.value.ValueViewer
import org.bson.BsonDocument
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The editor of one MongoDB collection: a filter, a sort and a projection as JSON, pages with the total count, and a
 * table, JSON or text view of the documents. The value panel shows the selected document as JSON and saves it with
 * `replaceOne`. Each change goes through the write rules of the connection.
 */
class MongoCollectionEditor(project: Project, file: SourceFile) : SourceEditor(project, file) {
  private val node = file.node!!
  private val database = node.path.getValue(MongoJson.DATABASE)
  private val collection = node.path.getValue(MongoJson.COLLECTION)

  /** A view has no documents of its own, so it cannot change. */
  private val readOnlyView = node.kind == NodeKind.VIEW

  enum class View(val key: String) { TABLE("mongo.view.table"), JSON("mongo.view.json"), TEXT("mongo.view.text") }

  private val model = ResultTableModel()
  private val table = JBTable(model).apply {
    autoResizeMode = JBTable.AUTO_RESIZE_OFF
    setDefaultRenderer(Any::class.java, ResultCellRenderer(this@MongoCollectionEditor.model))
    setDefaultEditor(Any::class.java, TypedCellEditor(project, this@MongoCollectionEditor.model))
    putClientProperty("terminateEditOnFocusLost", true)
    emptyText.text = DataBundle.message("data.editor.loading")
  }
  private val grid = DataGrid(project, file.connectionId, table, model, object : DataGrid.Host {
    override fun reload() = load()
  })
  private val filter = JBTextField(30).apply { emptyText.text = DataBundle.message("mongo.editor.filter.hint") }
  private val sort = JBTextField(14).apply { emptyText.text = DataBundle.message("mongo.editor.sort.hint") }
  private val projection = JBTextField(14).apply { emptyText.text = DataBundle.message("mongo.editor.projection.hint") }
  private val pageSize = ComboBox(DefaultComboBoxModel(arrayOf(50, 100, 200, 500))).apply { selectedItem = 100 }
  private val viewBox = ComboBox(DefaultComboBoxModel(View.entries.toTypedArray())).apply {
    renderer = textRenderer { DataBundle.message(it.key) }
  }
  private val pageLabel = JBLabel()
  private val previous = ActionLink("‹") { page(-1) }
  private val next = ActionLink("›") { page(+1) }
  private val status = JBLabel().apply { border = JBUI.Borders.empty(2, 8) }
  private val errorBanner = EditorNotificationPanel(EditorNotificationPanel.Status.Error).apply { isVisible = false }
  private val viewer = ValueViewer(project, this)
  private val splitter = JBSplitter(false, 0.65f)
  private val jsonView = TextView(project, this)
  private val textView = TextView(project, this)
  private val cards = JPanel(CardLayout())

  /** The documents of the page, in the order of the model rows. */
  private var documents: List<BsonDocument> = emptyList()
  private var offset = 0L
  private var total: Long? = null

  init {
    val actions = mutableListOf(
      action("data.editor.refresh", AllIcons.Actions.Refresh) { refresh() }.withShortcut(DataShortcut.REFRESH, content),
      action("mongo.editor.insert", AllIcons.General.Add, { !readOnlyView }) { insertDocument() }.withShortcut(DataShortcut.ADD, content),
      action("mongo.editor.delete", AllIcons.General.Remove, { !readOnlyView && selectedIds().isNotEmpty() && !table.isEditing }) { deleteDocuments() }.withShortcut(DataShortcut.DELETE, table),
      action("action.revert", AllIcons.Actions.Rollback, { model.hasChanges }) { model.revert() }.withShortcut(DataShortcut.REVERT, content),
      action("action.submit", AllIcons.Actions.Commit, { model.hasChanges || table.isEditing || viewer.hasChanges }) { save() }.withShortcut(DataShortcut.SUBMIT, content),
      Separator.getInstance(),
    )
    table.filterShortcut { filter }
    actions += grid.toolbarActions()
    actions += Separator.getInstance()
    actions += action("mongo.builder.action", AllIcons.General.Filter) { openBuilder() }
    actions += valuePanelToggle()
    val bar = toolbar("ReStudioMongoCollection", actions, table)
    val view = listOf(JBLabel(DataBundle.message("mongo.editor.view")), viewBox)
    val firstRow = WrapRow(bar, WrapRow.paging(grid.search, view, listOf(previous, pageLabel, next, pageSize)))
    val filters = JPanel(GridBagLayout()).apply {
      border = JBUI.Borders.empty(0, 6, 4, 6)
      val c = GridBagConstraints().apply { fill = GridBagConstraints.HORIZONTAL; insets = JBUI.insetsRight(6) }
      add(JBLabel(DataBundle.message("mongo.editor.filter")), c.apply { gridx = 0; weightx = 0.0 })
      add(filter, c.apply { gridx = 1; weightx = 0.6 })
      add(JBLabel(DataBundle.message("mongo.editor.sort")), c.apply { gridx = 2; weightx = 0.0 })
      add(sort, c.apply { gridx = 3; weightx = 0.2 })
      add(JBLabel(DataBundle.message("mongo.editor.projection")), c.apply { gridx = 4; weightx = 0.0 })
      add(projection, c.apply { gridx = 5; weightx = 0.2; insets = JBUI.emptyInsets() })
    }
    val north = JPanel(BorderLayout()).apply {
      add(firstRow, BorderLayout.NORTH)
      add(filters, BorderLayout.CENTER)
      add(errorBanner, BorderLayout.SOUTH)
      border = JBUI.Borders.customLineBottom(JBUI.CurrentTheme.ToolWindow.borderColor())
    }
    splitter.firstComponent = JBScrollPane(table)
    cards.add(splitter, View.TABLE.name)
    cards.add(jsonView, View.JSON.name)
    cards.add(textView, View.TEXT.name)
    content.add(north, BorderLayout.NORTH)
    content.add(cards, BorderLayout.CENTER)
    content.add(JPanel(BorderLayout()).apply {
      add(status, BorderLayout.WEST)
      add(grid.aggregates, BorderLayout.EAST)
    }, BorderLayout.SOUTH)
    listOf(filter, sort, projection).forEach { it.addActionListener { offset = 0; load() } }
    pageSize.addActionListener { offset = 0; load() }
    viewBox.addActionListener { (cards.layout as CardLayout).show(cards, (viewBox.item ?: View.TABLE).name) }
    table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showDocument() }
    viewer.onSave = { bytes -> saveDocument(String(bytes, Charsets.UTF_8)) }
    load()
  }

  private fun valuePanelToggle(): AnAction =
    object : ToggleAction(DataBundle.message("mongo.editor.document.panel"), null, AllIcons.Actions.PreviewDetails), DumbAware {
      override fun getActionUpdateThread() = ActionUpdateThread.EDT
      override fun isSelected(e: AnActionEvent) = splitter.secondComponent != null
      override fun setSelected(e: AnActionEvent, state: Boolean) {
        splitter.secondComponent = if (state) viewer else null
        if (state) showDocument()
      }
    }

  private val limit: Int get() = pageSize.item ?: 100

  /** Reads the current page with the total count. Unsaved cell changes are lost, so the user confirms. */
  private fun load() {
    if (model.hasChanges && Messages.showYesNoDialog(project, DataBundle.message("data.editor.discard"), node.name, null) != Messages.YES) return
    val query = MongoQuery(filter.text, sort.text, projection.text)
    status.foreground = JBColor.GRAY
    status.text = DataBundle.message("data.editor.loading")
    val from = offset
    background({ session ->
      val data = MongoCollectionData(session, database, collection)
      val page = data.page(query, from, limit)
      page to data.table(page, editable = !readOnlyView)
    }, failed = { e ->
      model.set(null)
      documents = emptyList()
      total = null
      pageLabel.text = ""
      previous.isEnabled = false
      next.isEnabled = false
      errorBanner.text = e.message ?: e.javaClass.simpleName
      errorBanner.isVisible = true
      status.text = ""
    }) { (page, result) ->
      errorBanner.isVisible = false
      documents = page.documents
      model.set(result)
      TableColumns.fit(table)
      table.emptyText.text = DataBundle.message("console.no.result")
      total = page.total
      jsonView.show(MongoJson.prettyArray(page.documents), "json")
      textView.show(MongoJson.lines(page.documents), "txt")
      val size = page.documents.size
      val first = if (size == 0) 0 else offset + 1
      pageLabel.text = total?.let { DataBundle.message("data.editor.page.total", first, offset + size, it) }
                       ?: DataBundle.message("data.editor.page", first, offset + size)
      previous.isEnabled = offset > 0
      next.isEnabled = total?.let { offset + size < it } ?: (size == limit)
      status.text = DataBundle.message("data.editor.status", page.millis) +
                    if (result.editTarget == null) "  " + DataBundle.message("data.editor.readonly") else ""
      viewer.show(null, false)
    }
  }

  /** The user asks for the documents again. A text in an open cell is a change too. */
  private fun refresh() {
    table.finishEditing()
    if (viewer.mayDiscard(node.name)) load()
  }

  private fun page(direction: Int) {
    offset = (offset + direction * limit).coerceAtLeast(0)
    load()
  }

  /** The `_id` values of the selected rows that are documents of the page. */
  private fun selectedIds() = table.selectedRows.map(table::convertRowIndexToModel)
    .filter { it < documents.size }.mapNotNull { documents[it][MongoJson.ID] }

  private fun selectedDocument(): BsonDocument? {
    val row = table.selectedRow.takeIf { it >= 0 }?.let(table::convertRowIndexToModel) ?: return null
    return documents.getOrNull(row)
  }

  private fun showDocument() {
    if (splitter.secondComponent == null) return
    val document = selectedDocument() ?: return viewer.show(null, false)
    viewer.show(MongoJson.pretty(document).toByteArray(), !readOnlyView && document.containsKey(MongoJson.ID))
  }

  /** The value panel saves the whole document with `replaceOne`. */
  private fun saveDocument(json: String) {
    val id = selectedDocument()?.get(MongoJson.ID) ?: return
    if (!allowWrite()) return viewer.saved(DataBundle.message("source.write.cancelled"))
    background({ session -> MongoCollectionData(session, database, collection).replace(id, json) }, failed = { e ->
      viewer.saved(e.message ?: e.javaClass.simpleName)
    }) {
      viewer.saved(null)
      load()
    }
  }

  private fun insertDocument() {
    val dialog = JsonDialog(project, DataBundle.message("mongo.editor.insert"), DataBundle.message("mongo.editor.insert.label"), "{\n  \n}") {
      MongoJson.document(it)
    }
    if (!dialog.showAndGet() || !allowWrite()) return
    background({ session -> MongoCollectionData(session, database, collection).insert(dialog.text) }) { id ->
      status.text = DataBundle.message("mongo.editor.inserted", MongoJson.show(id).orEmpty())
      load()
    }
  }

  private fun deleteDocuments() {
    val ids = selectedIds()
    if (ids.isEmpty()) return
    val question = DataBundle.message("mongo.editor.delete.confirm", ids.size, collection)
    if (Messages.showYesNoDialog(project, question, DataBundle.message("mongo.editor.delete"), Messages.getWarningIcon()) != Messages.YES) return
    if (!allowWrite(confirmed = true)) return
    background({ session -> MongoCollectionData(session, database, collection).delete(ids) }) { count ->
      status.text = DataBundle.message("mongo.deleted", count)
      load()
    }
  }

  /** The value panel writes its document at once. Without a change there, the changes of the table go to the server. */
  private fun save() {
    if (viewer.hasChanges) viewer.saveChanges() else submit()
  }

  /** Writes the cell changes, the new rows and the deleted rows of the table, like the data editor. */
  private fun submit() {
    table.finishEditing()
    if (!model.hasChanges) return
    if (!CellErrors.check(project, table, model)) return
    val target = model.table?.editTarget ?: return
    val edits = model.edits()
    if (!allowWrite()) return
    background({ session -> session.applyEdits(target, edits) }, failed = { e ->
      Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, DataBundle.message("edit.error.title"))
    }) {
      model.revert()
      load()
    }
  }

  private fun openBuilder() {
    background({ session -> MongoCollectionData(session, database, collection).fields() }) { fields ->
      val dialog = MongoQueryBuilderDialog(project, fields)
      if (dialog.showAndGet()) {
        filter.text = dialog.filter
        offset = 0
        load()
      }
    }
  }

  /** The number of documents on the page, for the tests. */
  override val loadedRows: Int get() = model.rowCount

  override fun getPreferredFocusedComponent(): JComponent = table
  override fun isModified(): Boolean = model.hasChanges
}
