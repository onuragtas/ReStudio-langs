package dev.restudio.data.discover

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.platform.ide.progress.withModalProgress
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBLabel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataPasswords
import dev.restudio.data.model.DataSessions
import dev.restudio.data.ui.ConnectionDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.util.UUID
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.table.AbstractTableModel

/** Adds the found connections to Databases. Nothing is saved before the user confirms a dialog. */
object ConnectionImport {
  /** Opens the connection dialog with the found values, so the user can test and change them. */
  fun addOne(project: Project, found: FoundConnection) {
    val config = prepare(project, found, names())
    val dialog = ConnectionDialog(project, config, found.password)
    if (!dialog.showAndGet()) return
    save(project, listOf(New(config, dialog.password.ifEmpty { null }, found)))
    val sshSecret = dialog.sshSecret.ifEmpty { null } ?: return
    DataSessions.getInstance(project).scope.launch(Dispatchers.IO) { DataPasswords.setSsh(config.id, sshSecret) }
  }

  /** Reads the whole project and shows the result. */
  fun importFromProject(project: Project) {
    DataSessions.getInstance(project).scope.launch {
      val all = withModalProgress(project, DataBundle.message("discover.progress")) { ProjectConnections.getInstance(project).scanProject() }
      withContext(Dispatchers.EDT) {
        if (all.isEmpty()) Messages.showInfoMessage(project, DataBundle.message("discover.none"), DataBundle.message("discover.title"))
        else choose(project, all)
      }
    }
  }

  fun choose(project: Project, all: List<ProjectConnection>) {
    val dialog = ImportConnectionsDialog(project, all)
    if (dialog.showAndGet()) saveAll(project, dialog.selected)
  }

  internal fun saveAll(project: Project, selected: List<Pair<FoundConnection, String>>) {
    val names = names()
    save(project, selected.map { (found, name) -> New(prepare(project, found, names, name).also { names += it.name }, found.password, found) })
  }

  private fun names(): MutableSet<String> = DataConnections.getInstance().all.mapTo(HashSet()) { it.name }

  /** The connections of all projects are in one list, so a new one goes into the group of its project. */
  private fun prepare(project: Project, found: FoundConnection, used: Set<String>, name: String = found.config.name): ConnectionConfig =
    found.config.copy().also {
      it.group = project.name
      it.name = sequenceOf(name, "$name (${server(it)})").plus(generateSequence(2) { n -> n + 1 }.map { n -> "$name $n" }).first { text -> text !in used }
    }

  private fun server(config: ConnectionConfig): String = when {
    config.kind.usesFile -> config.file
    config.usesUrl -> UrlAddress.of(config.url).substringBefore(',').substringBefore(':')
    else -> config.endpoints().firstOrNull()?.first.orEmpty()
  }

  internal class New(val config: ConnectionConfig, val password: String?, val found: FoundConnection)

  internal fun save(project: Project, connections: List<New>) {
    for (new in connections) {
      // The id must be known before the save, because the save reads the open files again.
      new.config.id = UUID.randomUUID().toString()
      ProjectConnections.getInstance(project).rememberAdded(new.found, new.config.id)
      DataConnections.getInstance().save(new.config)
    }
    // The password safe can block, so it runs in the background.
    DataSessions.getInstance(project).scope.launch(Dispatchers.IO) {
      for (new in connections) DataPasswords.set(new.config.id, new.password)
    }
    ToolWindowManager.getInstance(project).getToolWindow("Databases")?.show()
  }
}

/** The list of the found connections. The user selects the ones to add and can change their names. */
class ImportConnectionsDialog(project: Project, private val all: List<ProjectConnection>) : DialogWrapper(project) {
  private val chosen = BooleanArray(all.size) { !all[it].isExample && all[it].found.note != FoundNote.NOT_PUBLISHED }
  private val names = Array(all.size) { all[it].found.config.name }

  internal val model: AbstractTableModel = object : AbstractTableModel() {
    override fun getRowCount() = all.size
    override fun getColumnCount() = COLUMNS.size
    override fun getColumnName(column: Int): String = if (column == 0) "" else DataBundle.message(COLUMNS[column])
    override fun getColumnClass(column: Int): Class<*> = if (column == 0) Boolean::class.javaObjectType else String::class.java
    override fun isCellEditable(row: Int, column: Int) = column <= 1
    override fun getValueAt(row: Int, column: Int): Any = all[row].let { one ->
      when (column) {
        0 -> chosen[row]
        1 -> names[row]
        2 -> one.found.config.kind.displayName
        3 -> one.found.config.location()
        4 -> one.found.config.user
        5 -> if (one.found.password != null) DataBundle.message("discover.password.found") else ""
        6 -> one.place
        else -> when (one.found.note) {
          FoundNote.NONE -> one.found.config.connectionType.takeIf { it.name != "NONE" }?.name.orEmpty()
          FoundNote.NOT_PUBLISHED -> DataBundle.message("discover.note.not.published")
          FoundNote.CONTAINER_HOST -> DataBundle.message("discover.note.container")
        }
      }
    }

    override fun setValueAt(value: Any?, row: Int, column: Int) {
      if (column == 0) chosen[row] = value == true else names[row] = value?.toString()?.trim()?.ifEmpty { null } ?: return
      fireTableCellUpdated(row, column)
      isOKActionEnabled = chosen.any { it }
    }
  }

  /** The selected connections and their names. */
  val selected: List<Pair<FoundConnection, String>> get() = all.indices.filter { chosen[it] }.map { all[it].found to names[it] }

  private val table = object : JBTable(model) {
    // The long paths and addresses do not fit.
    override fun getToolTipText(event: java.awt.event.MouseEvent): String? {
      val row = rowAtPoint(event.point)
      val column = columnAtPoint(event.point)
      return if (row < 0 || column < 1) null else getValueAt(row, column).toString().ifEmpty { null }
    }
  }

  init {
    title = DataBundle.message("discover.title")
    setOKButtonText(DataBundle.message("discover.add"))
    table.putClientProperty("terminateEditOnFocusLost", true)
    for ((column, width) in WIDTHS.withIndex()) table.columnModel.getColumn(column).preferredWidth = JBUI.scale(width)
    table.columnModel.getColumn(0).maxWidth = JBUI.scale(WIDTHS[0])
    init()
    isOKActionEnabled = chosen.any { it }
  }

  override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
    add(JBLabel(DataBundle.message("discover.hint")), BorderLayout.NORTH)
    add(ScrollPaneFactory.createScrollPane(table), BorderLayout.CENTER)
    preferredSize = JBUI.size(WIDTHS.sum(), (90 + 24 * all.size).coerceIn(220, 520))
  }

  override fun getPreferredFocusedComponent(): JComponent = table
  override fun getDimensionServiceKey(): String = "ReStudio.Data.ImportConnections"

  override fun doOKAction() {
    if (table.isEditing) table.cellEditor.stopCellEditing()
    super.doOKAction()
  }

  private companion object {
    val COLUMNS = listOf("", "discover.column.name", "discover.column.kind", "discover.column.address", "discover.column.user", "discover.column.password", "discover.column.place", "discover.column.note")
    val WIDTHS = listOf(32, 110, 120, 230, 90, 80, 210, 200)
  }
}
