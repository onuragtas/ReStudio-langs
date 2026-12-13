package dev.restudio.data.admin

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.model.DataSessions
import dev.restudio.data.schema.requireJdbc
import dev.restudio.data.ui.TableDataFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Action
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JProgressBar

/**
 * Finds a value in all the tables of a schema. The search runs in the background, one table after the other, and the
 * user can stop it. A double-click on a found row opens the row in the data editor. The dialog is not modal.
 */
class ValueSearchDialog private constructor(
  private val project: Project,
  private val connectionId: String,
  private val connectionName: String,
  private val initialSchema: String?,
) : DialogWrapper(project, true, IdeModalityType.MODELESS) {
  private val sessions = DataSessions.getInstance(project)
  private val schemaBox = ComboBox<SchemaRef>()
  private val valueField = JBTextField(30)
  private val modeBox = ComboBox(SearchMode.entries.toTypedArray()).apply {
    renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: SearchMode -> DataBundle.message("admin.search.mode.${it.name.lowercase()}") }
  }
  private val filterBox = ComboBox(ColumnFilter.entries.toTypedArray()).apply {
    renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: ColumnFilter -> DataBundle.message("admin.search.filter.${it.name.lowercase()}") }
  }
  private val searchButton = JButton(DataBundle.message("admin.search.run"))
  private val progress = JProgressBar()
  private val status = JBLabel(" ")
  private val hits = mutableListOf<SearchHit>()
  private val resultModel = AdminTableModel(listOf("table", "columns", "value").map { DataBundle.message("admin.search.column.$it") })
  private val resultTable = AdminTableModel.table(resultModel)
  private var job: Job? = null

  init {
    title = DataBundle.message("admin.search.title", connectionName)
    setCancelButtonText(DataBundle.message("admin.search.close"))
    searchButton.addActionListener { if (job == null) search() else stop() }
    valueField.addActionListener { if (job == null) search() }
    resultTable.addMouseListener(object : MouseAdapter() {
      override fun mouseClicked(e: MouseEvent) {
        if (e.clickCount != 2) return
        val row = resultTable.selectedRow.takeIf { it >= 0 }?.let(resultTable::convertRowIndexToModel) ?: return
        val hit = hits[row]
        TableDataFile.open(project, connectionId, connectionName, hit.table, hit.where)
      }
    })
    init()
    loadSchemas()
  }

  override fun createActions(): Array<Action> = arrayOf(cancelAction)

  override fun createCenterPanel(): JComponent {
    val form = FormBuilder.createFormBuilder()
      .addLabeledComponent(DataBundle.message("admin.grant.schema"), schemaBox)
      .addLabeledComponent(DataBundle.message("admin.search.value"), valueField)
      .addLabeledComponent(DataBundle.message("admin.search.mode"), JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
        add(modeBox)
        add(JBLabel(DataBundle.message("admin.search.filter")))
        add(filterBox)
        add(searchButton)
      })
      .addComponent(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        add(progress, BorderLayout.CENTER)
        add(status, BorderLayout.EAST)
      })
      .panel
    return JPanel(BorderLayout()).apply {
      add(form, BorderLayout.NORTH)
      add(JBScrollPane(resultTable).apply { preferredSize = Dimension(JBUI.scale(720), JBUI.scale(360)) }, BorderLayout.CENTER)
    }
  }

  override fun getPreferredFocusedComponent(): JComponent = valueField

  private fun loadSchemas() {
    sessions.scope.launch {
      val result = runCatching { sessions.use(connectionId) { AdminData(it.requireJdbc()).schemas() } }
      withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
        result.onSuccess { schemas ->
          schemas.forEach(schemaBox::addItem)
          schemas.firstOrNull { it.name == initialSchema }?.let { schemaBox.item = it }
        }
        result.onFailure { status.text = it.message ?: it.javaClass.simpleName }
      }
    }
  }

  /** Reads the tables of the schema, then searches them one after the other. The session is free between two tables. */
  private fun search() {
    val schema = schemaBox.item ?: return
    val value = valueField.text
    val mode = modeBox.item ?: SearchMode.CONTAINS
    val filter = filterBox.item ?: ColumnFilter.TEXT
    if (value.isEmpty()) return
    if (mode == SearchMode.NUMBER && value.trim().toBigDecimalOrNull() == null) {
      status.text = DataBundle.message("admin.search.not.number")
      return
    }
    hits.clear()
    resultModel.set(emptyList())
    searchButton.text = DataBundle.message("admin.search.stop")
    progress.value = 0
    job = sessions.scope.launch {
      var failed = 0
      val outcome = runCatching {
        val tables = sessions.use(connectionId) { AdminData(it.requireJdbc()).tables(schema) }
        withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) { progress.maximum = tables.size.coerceAtLeast(1) }
        for ((index, table) in tables.withIndex()) {
          ensureActive()
          val found = runCatching {
            sessions.use(connectionId) { ValueSearch.search(it.requireJdbc(), schema, table, value, mode, filter, ROWS_PER_TABLE) }
          }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrElse { failed++; emptyList() }
          withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
            add(found)
            progress.value = index + 1
            status.text = DataBundle.message("admin.search.progress", index + 1, tables.size, hits.size)
          }
          if (hits.size >= MAX_HITS) break
        }
      }
      withContext(Dispatchers.EDT + ModalityState.any().asContextElement() + kotlinx.coroutines.NonCancellable) {
        job = null
        searchButton.text = DataBundle.message("admin.search.run")
        val error = outcome.exceptionOrNull()
        status.text = when {
          error is kotlinx.coroutines.CancellationException -> DataBundle.message("admin.search.stopped", hits.size)
          error != null -> error.message ?: error.javaClass.simpleName
          failed > 0 -> DataBundle.message("admin.search.done.failed", hits.size, failed)
          else -> DataBundle.message("admin.search.done", hits.size)
        }
      }
    }
  }

  private fun add(found: List<SearchHit>) {
    if (found.isEmpty()) return
    hits += found
    resultModel.set(hits.map { listOf(it.table.name, it.columns.joinToString(", "), it.value) })
  }

  /** Stops the search: the coroutine ends, and the database stops the running query. */
  private fun stop() {
    job?.cancel()
    sessions.cancel(connectionId)
  }

  override fun dispose() {
    if (job != null) stop()
    super.dispose()
  }

  companion object {
    private const val ROWS_PER_TABLE = 100
    private const val MAX_HITS = 1000

    /** Opens the dialog for the connection. [schema] is the schema to select first, or null. */
    fun show(project: Project, connectionId: String, connectionName: String, schema: String?) {
      ValueSearchDialog(project, connectionId, connectionName, schema).show()
    }
  }
}
