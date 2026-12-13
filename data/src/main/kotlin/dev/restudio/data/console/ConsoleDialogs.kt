package dev.restudio.data.console

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import java.awt.BorderLayout
import java.awt.event.ActionEvent
import java.awt.event.MouseEvent
import java.text.DateFormat
import java.util.Date
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent
import javax.swing.table.AbstractTableModel

/** Asks the values of the query parameters. The fields show the values of the last run. */
class ParametersDialog(
  project: Project,
  private val parameters: List<QueryParameters.Parameter>,
  defaults: Map<String, String>,
) : DialogWrapper(project) {
  private val fields = parameters.associate { it.key to JBTextField(defaults[it.key].orEmpty(), 30) }

  init {
    title = DataBundle.message("parameters.title")
    init()
  }

  override fun createCenterPanel(): JComponent = panel {
    row { comment(DataBundle.message("parameters.comment")) }
    for (parameter in parameters) {
      row(label(parameter)) { cell(fields.getValue(parameter.key)).align(AlignX.FILL) }
    }
  }

  override fun getPreferredFocusedComponent(): JComponent? = fields.values.firstOrNull()

  /** The values that the user typed, by the parameter key, or null when the user cancels. */
  fun ask(): Map<String, String>? = if (showAndGet()) fields.mapValues { it.value.text } else null

  companion object {
    fun label(parameter: QueryParameters.Parameter): String = when (parameter.kind) {
      QueryParameters.Kind.NAMED -> ":" + parameter.key
      QueryParameters.Kind.POSITIONAL -> DataBundle.message("parameters.positional", parameter.key.removePrefix("?"))
      QueryParameters.Kind.VARIABLE -> "\${" + parameter.key + "}"
    }
  }
}

/**
 * The query history of one connection, with a search field. OK inserts the selected statement into the console; Run
 * runs it.
 */
class QueryHistoryDialog(project: Project, private val connectionId: String) : DialogWrapper(project) {
  private val search = SearchTextField(false)
  private var entries: List<QueryHistory.Entry> = QueryHistory.entries(connectionId)
  private val format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
  private val model = object : AbstractTableModel() {
    override fun getRowCount() = entries.size
    override fun getColumnCount() = 4
    override fun getColumnName(column: Int): String = DataBundle.message(COLUMNS[column])
    override fun getValueAt(row: Int, column: Int): Any {
      val entry = entries[row]
      return when (column) {
        0 -> format.format(Date(entry.time))
        1 -> entry.millis.toString()
        2 -> entry.error?.let { DataBundle.message("history.failed") } ?: ""
        else -> entry.text.replace(Regex("\\s+"), " ").trim()
      }
    }
  }
  private val table = JBTable(model).apply {
    setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
    emptyText.text = DataBundle.message("history.empty")
    columnModel.getColumn(0).preferredWidth = JBUI.scale(140)
    columnModel.getColumn(1).preferredWidth = JBUI.scale(60)
    columnModel.getColumn(2).preferredWidth = JBUI.scale(60)
    columnModel.getColumn(3).preferredWidth = JBUI.scale(520)
  }

  /** True when the user chose Run. */
  var run: Boolean = false
    private set

  /** The statement that the user chose. */
  val selected: String? get() = table.selectedRow.takeIf { it >= 0 }?.let { entries[it].text }

  init {
    title = DataBundle.message("history.title")
    setOKButtonText(DataBundle.message("history.insert"))
    search.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
      override fun textChanged(e: DocumentEvent) = filter()
    })
    object : DoubleClickListener() {
      override fun onDoubleClick(event: MouseEvent): Boolean {
        if (selected == null) return false
        doOKAction()
        return true
      }
    }.installOn(table)
    init()
    if (entries.isNotEmpty()) table.setRowSelectionInterval(0, 0)
  }

  private fun filter() {
    entries = QueryHistory.search(connectionId, search.text)
    model.fireTableDataChanged()
    if (entries.isNotEmpty()) table.setRowSelectionInterval(0, 0)
  }

  override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
    add(search, BorderLayout.NORTH)
    add(JBScrollPane(table).apply { preferredSize = JBUI.size(820, 420) }, BorderLayout.CENTER)
  }

  override fun createActions(): Array<Action> = arrayOf(okAction, object : AbstractAction(DataBundle.message("history.run")) {
    override fun actionPerformed(e: ActionEvent) {
      if (selected == null) return
      run = true
      doOKAction()
    }
  }, cancelAction)

  override fun getPreferredFocusedComponent(): JComponent = search.textEditor

  companion object {
    private val COLUMNS = listOf("history.column.time", "history.column.millis", "history.column.status", "history.column.text")
  }
}
