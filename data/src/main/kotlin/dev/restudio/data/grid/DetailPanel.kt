package dev.restudio.data.grid

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.Relation
import dev.restudio.data.model.DataSessions
import dev.restudio.data.ui.ResultCellRenderer
import dev.restudio.data.ui.ResultTableModel
import dev.restudio.data.ui.TableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JPanel

/**
 * The master/detail view: the rows of another table that point to the selected row of the grid. The box selects the
 * foreign key when more tables point to the table.
 */
class DetailPanel(private val project: Project, private val connectionId: String, private val grid: DataGrid) : JPanel(BorderLayout()) {
  private val relations = DefaultComboBoxModel<Relation>()
  private val box = ComboBox(relations).apply {
    renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: Relation -> "${it.from.name} (${it.fromColumns.joinToString()})" }
  }
  private val model = ResultTableModel()
  private val table = JBTable(model).apply {
    autoResizeMode = JBTable.AUTO_RESIZE_OFF
    setDefaultRenderer(Any::class.java, ResultCellRenderer(this@DetailPanel.model))
  }
  private val status = JBLabel().apply { border = JBUI.Borders.empty(0, 8) }
  private var shownRow = -2
  private var shownRelation: Relation? = null

  init {
    add(JPanel(BorderLayout()).apply {
      add(JBLabel(DataBundle.message("grid.detail.label")).apply { border = JBUI.Borders.empty(0, 6) }, BorderLayout.WEST)
      add(box, BorderLayout.CENTER)
      add(status, BorderLayout.EAST)
    }, BorderLayout.NORTH)
    add(JBScrollPane(table), BorderLayout.CENTER)
    box.addActionListener { update() }
    grid.table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting && isShowing) update() }
  }

  /** Reads the relations again and shows the rows of the selected row. */
  fun refresh() {
    val incoming = grid.incoming()
    val selected = box.selectedItem as? Relation
    if ((0 until relations.size).map(relations::getElementAt) != incoming) {
      relations.removeAllElements()
      incoming.forEach(relations::addElement)
      if (selected in incoming) box.selectedItem = selected
    }
    shownRow = -2
    update()
  }

  private fun update() {
    // The relations load after the rows, so a panel that opened early fills its box later.
    if (relations.size == 0 && grid.incoming().isNotEmpty()) grid.incoming().forEach(relations::addElement)
    val relation = box.selectedItem as? Relation
    val row = grid.focusedRow
    if (relation == null) {
      model.set(null)
      status.text = DataBundle.message("grid.detail.none")
      return
    }
    if (row == shownRow && relation == shownRelation) return
    shownRow = row
    shownRelation = relation
    val where = grid.referencingWhere(relation, row)
    if (where == null) {
      model.set(null)
      status.text = ""
      return
    }
    val sessions = DataSessions.getInstance(project)
    sessions.scope.launch {
      val result = runCatching {
        sessions.use(connectionId) { session ->
          session.pageQuery(relation.from, where, "", MAX_ROWS, 0)?.let { session.execute(it) as? QueryResult.Table }
        }
      }
      withContext(Dispatchers.EDT) {
        // A newer selection shows its own rows.
        if (shownRow != row || shownRelation != relation) return@withContext
        val rows = result.getOrNull()
        model.set(rows?.copy(editTarget = null))
        TableColumns.fit(table)
        status.text = result.exceptionOrNull()?.message ?: DataBundle.message("grid.detail.rows", rows?.rows?.size ?: 0)
      }
    }
  }

  /** The number of the detail rows, for the tests. */
  val rowCount: Int get() = model.rowCount

  private companion object {
    const val MAX_ROWS = 200
  }
}
