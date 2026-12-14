package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.api.QueryResult
import dev.restudio.data.elastic.ElasticIndexData
import dev.restudio.data.elastic.ElasticSession
import dev.restudio.data.grid.DataGrid
import dev.restudio.data.value.ValueViewer
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The editor of one Elasticsearch index. The documents tab searches with the query DSL in pages; the document panel
 * shows the `_source` of the selected hit and saves it. The other tabs show the mapping, the settings and the aliases.
 */
class ElasticIndexEditor(project: Project, file: SourceFile) : SourceEditor(project, file) {
  private val index = file.node!!.path.getValue(ElasticSession.INDEX)
  private val tabs = JBTabbedPane()

  // Documents
  private val model = ResultTableModel()
  private val table = JBTable(model).apply {
    autoResizeMode = JBTable.AUTO_RESIZE_OFF
    setDefaultRenderer(Any::class.java, ResultCellRenderer(this@ElasticIndexEditor.model))
    setDefaultEditor(Any::class.java, TypedCellEditor(project, this@ElasticIndexEditor.model))
    putClientProperty("terminateEditOnFocusLost", true)
  }
  private val grid = DataGrid(project, file.connectionId, table, model, object : DataGrid.Host {
    override fun reload() = search()
  })
  private val query = jsonField(project, "", 4)
  private val sort = JBTextField(20).apply { emptyText.text = DataBundle.message("elastic.editor.sort.hint") }
  private val pageSize = ComboBox(DefaultComboBoxModel(arrayOf(50, 100, 200, 500))).apply { selectedItem = 100 }
  private val pageLabel = JBLabel()
  private val previous = ActionLink("‹") { page(-1) }
  private val next = ActionLink("›") { page(+1) }
  private val status = JBLabel().apply { border = JBUI.Borders.empty(2, 8) }
  private val errorBanner = EditorNotificationPanel(EditorNotificationPanel.Status.Error).apply { isVisible = false }
  private val viewer = ValueViewer(project, this)
  private var ids: List<String> = emptyList()
  private var sources: List<com.google.gson.JsonObject> = emptyList()
  private var from = 0
  private var total: Long? = null

  // Mapping, settings, aliases
  private val mapping = TextView(project, this)
  private val settings = TextView(project, this)
  private val aliases = ResultView()

  init {
    tabs.addTab(DataBundle.message("elastic.editor.documents"), documentsPanel())
    tabs.addTab(DataBundle.message("elastic.editor.mapping"), textPanel(mapping, "elastic.editor.mapping.add") { addMapping() })
    tabs.addTab(DataBundle.message("elastic.editor.settings"), textPanel(settings, "elastic.editor.settings.change") { changeSettings() })
    tabs.addTab(DataBundle.message("elastic.editor.aliases"), aliasesPanel())
    tabs.addChangeListener { loadTab() }
    content.add(tabs, BorderLayout.CENTER)
    // Refresh keeps the page. The Search button starts at the first page.
    content.onShortcut(DataShortcut.REFRESH) {
      table.finishEditing()
      if (tabs.selectedIndex != 0 || viewer.mayDiscard(index)) loadTab()
    }
    search()
  }

  private fun documentsPanel(): JComponent {
    val actions = mutableListOf(
      action("elastic.editor.search", AllIcons.Actions.Find) { from = 0; search() },
      action("elastic.editor.add", AllIcons.General.Add) { addDocument() }.withShortcut(DataShortcut.ADD, table),
      action("elastic.editor.delete", AllIcons.General.Remove, { selectedIds().isNotEmpty() && !table.isEditing }) { deleteDocuments() }.withShortcut(DataShortcut.DELETE, table),
      action("action.revert", AllIcons.Actions.Rollback, { model.hasChanges }) { model.revert() }.withShortcut(DataShortcut.REVERT, content),
      action("action.submit", AllIcons.Actions.Commit, { model.hasChanges || table.isEditing || viewer.hasChanges }) { save() }.withShortcut(DataShortcut.SUBMIT, content),
      Separator.getInstance(),
    )
    table.filterShortcut { query }
    actions += grid.toolbarActions()
    val order = listOf(JBLabel(DataBundle.message("elastic.editor.sort")), sort)
    val firstRow = WrapRow(toolbar("ReStudioElasticIndex", actions, table),
                           WrapRow.paging(grid.search, order, listOf(previous, pageLabel, next, pageSize)))
    val queryRow = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
      border = JBUI.Borders.empty(0, 6, 4, 6)
      add(JBLabel(DataBundle.message("elastic.editor.query")), BorderLayout.WEST)
      add(query, BorderLayout.CENTER)
      add(JButton(DataBundle.message("elastic.editor.search")).apply { addActionListener { from = 0; search() } }, BorderLayout.EAST)
    }
    val north = JPanel(BorderLayout()).apply {
      add(firstRow, BorderLayout.NORTH)
      add(queryRow, BorderLayout.CENTER)
      add(errorBanner, BorderLayout.SOUTH)
    }
    sort.addActionListener { from = 0; search() }
    pageSize.addActionListener { from = 0; search() }
    table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showDocument() }
    viewer.onSave = { saveDocument(String(it, Charsets.UTF_8)) }
    return JPanel(BorderLayout()).apply {
      add(north, BorderLayout.NORTH)
      add(JBSplitter(false, 0.65f).apply {
        firstComponent = JBScrollPane(table)
        secondComponent = viewer
      }, BorderLayout.CENTER)
      add(JPanel(BorderLayout()).apply {
        add(status, BorderLayout.WEST)
        add(grid.aggregates, BorderLayout.EAST)
      }, BorderLayout.SOUTH)
    }
  }

  private fun textPanel(view: TextView, key: String, change: () -> Unit) = JPanel(BorderLayout()).apply {
    add(toolbar("ReStudioElasticIndexText", listOf(
      action("data.editor.refresh", AllIcons.Actions.Refresh) { loadTab() }.withShortcut(DataShortcut.REFRESH, view),
      action(key, AllIcons.Actions.Edit, run = change),
    ), view), BorderLayout.NORTH)
    add(view, BorderLayout.CENTER)
  }

  private fun aliasesPanel() = JPanel(BorderLayout()).apply {
    add(toolbar("ReStudioElasticAliases", listOf(
      action("data.editor.refresh", AllIcons.Actions.Refresh) { loadTab() }.withShortcut(DataShortcut.REFRESH, aliases.table),
      action("elastic.alias.add", AllIcons.General.Add) { addAlias() }.withShortcut(DataShortcut.ADD, aliases.table),
      action("elastic.alias.remove", AllIcons.General.Remove, { aliases.table.selectedRowCount > 0 }) { removeAlias() },
    ), aliases.table), BorderLayout.NORTH)
    add(JBScrollPane(aliases.table), BorderLayout.CENTER)
  }

  private fun loadTab() {
    when (tabs.selectedIndex) {
      0 -> search()
      1 -> background({ ElasticIndexData(it, index).mapping() }) { mapping.show(it, "json") }
      2 -> background({ ElasticIndexData(it, index).settings() }) { settings.show(it, "json") }
      3 -> background({ ElasticIndexData(it, index).aliases() }) { list ->
        aliases.set(QueryResult.Table(listOf("alias"), list.map { listOf(it) }, false, 0))
      }
    }
  }

  private val limit: Int get() = pageSize.item ?: 100

  private fun search() {
    if (model.hasChanges && Messages.showYesNoDialog(project, DataBundle.message("data.editor.discard"), index, null) != Messages.YES) return
    val queryText = query.text
    val sortText = sort.text
    val offset = from
    status.text = DataBundle.message("data.editor.loading")
    background({ ElasticIndexData(it, index).search(queryText, sortText, offset, limit) }, failed = { e ->
      model.set(null)
      ids = emptyList()
      sources = emptyList()
      errorBanner.text = e.message ?: e.javaClass.simpleName
      errorBanner.isVisible = true
      status.text = ""
    }) { page ->
      errorBanner.isVisible = false
      ids = page.ids
      sources = page.sources
      total = page.total
      model.set(page.table)
      TableColumns.fit(table)
      val size = page.ids.size
      val first = if (size == 0) 0 else offset + 1
      pageLabel.text = total?.let { DataBundle.message("data.editor.page.total", first, offset + size, it) }
                       ?: DataBundle.message("data.editor.page", first, offset + size)
      previous.isEnabled = offset > 0
      next.isEnabled = total?.let { offset + size < it } ?: (size == limit)
      status.text = DataBundle.message("data.editor.status", page.table.millis)
      viewer.show(null, false)
    }
  }

  private fun page(direction: Int) {
    from = (from + direction * limit).coerceAtLeast(0)
    search()
  }

  private fun selectedRows() = table.selectedRows.map(table::convertRowIndexToModel).filter { it < ids.size }
  private fun selectedIds() = selectedRows().map { ids[it] }

  private fun showDocument() {
    val row = selectedRows().firstOrNull() ?: return viewer.show(null, false)
    viewer.show(GSON.toJson(sources[row]).toByteArray(), true)
  }

  private fun saveDocument(json: String) {
    val id = selectedIds().firstOrNull() ?: return
    if (!allowWrite()) return viewer.saved(DataBundle.message("source.write.cancelled"))
    background({ ElasticIndexData(it, index).save(id, json) }, failed = { e -> viewer.saved(e.message ?: e.javaClass.simpleName) }) {
      viewer.saved(null)
      search()
    }
  }

  private fun addDocument() {
    val dialog = JsonDialog(project, DataBundle.message("elastic.editor.add"), DataBundle.message("elastic.editor.add.label"), "{\n  \n}") {
      ElasticIndexData.parseObject(it)
    }
    if (!dialog.showAndGet() || !allowWrite()) return
    background({ ElasticIndexData(it, index).save(null, dialog.text) }) { id ->
      status.text = DataBundle.message("elastic.editor.added", id)
      search()
    }
  }

  private fun deleteDocuments() {
    val list = selectedIds()
    val question = DataBundle.message("elastic.editor.delete.confirm", list.size, index)
    if (Messages.showYesNoDialog(project, question, DataBundle.message("elastic.editor.delete"), Messages.getWarningIcon()) != Messages.YES) return
    if (!allowWrite(confirmed = true)) return
    background({ ElasticIndexData(it, index).delete(list) }) { search() }
  }

  /** The value panel writes its document at once. Without a change there, the changes of the table go to the server. */
  private fun save() {
    if (viewer.hasChanges) viewer.saveChanges() else submit()
  }

  private fun submit() {
    table.finishEditing()
    if (!model.hasChanges) return
    if (!CellErrors.check(project, table, model)) return
    val target = model.table?.editTarget ?: return
    val edits = model.edits()
    if (!allowWrite()) return
    background({ it.applyEdits(target, edits) }) {
      model.revert()
      search()
    }
  }

  private fun addMapping() {
    val dialog = JsonDialog(project, DataBundle.message("elastic.editor.mapping.add"), DataBundle.message("elastic.editor.mapping.label"),
                            "{\n  \"properties\": {\n    \n  }\n}") { ElasticIndexData.parseObject(it) }
    if (!dialog.showAndGet() || !allowWrite()) return
    background({ ElasticIndexData(it, index).putMapping(dialog.text) }) { loadTab() }
  }

  private fun changeSettings() {
    val dialog = JsonDialog(project, DataBundle.message("elastic.editor.settings.change"), DataBundle.message("elastic.editor.settings.label"),
                            "{\n  \"index\": {\n    \"number_of_replicas\": 0\n  }\n}") { ElasticIndexData.parseObject(it) }
    if (!dialog.showAndGet() || !allowWrite()) return
    background({ ElasticIndexData(it, index).putSettings(dialog.text) }) { loadTab() }
  }

  private fun addAlias() {
    val alias = Messages.showInputDialog(project, DataBundle.message("elastic.alias.name"), DataBundle.message("elastic.alias.add"), null)
      ?.trim()?.takeIf { it.isNotEmpty() } ?: return
    if (!allowWrite()) return
    background({ ElasticIndexData(it, index).addAlias(alias) }) { loadTab() }
  }

  private fun removeAlias() {
    val list = aliases.selectedAll(0).filterNotNull()
    if (list.isEmpty()) return
    if (Messages.showYesNoDialog(project, DataBundle.message("elastic.alias.remove.confirm", list.joinToString(", "), index),
                                 DataBundle.message("elastic.alias.remove"), Messages.getWarningIcon()) != Messages.YES) return
    if (!allowWrite(confirmed = true)) return
    background({ session -> list.forEach { ElasticIndexData(session, index).removeAlias(it) } }) { loadTab() }
  }

  override val loadedRows: Int get() = model.rowCount

  override fun getPreferredFocusedComponent(): JComponent = table
  override fun isModified(): Boolean = model.hasChanges

  companion object {
    private val GSON = com.google.gson.GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()
  }
}
