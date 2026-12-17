package dev.restudio.data.discover

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ComboBoxTableRenderer
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.platform.ide.progress.withModalProgress
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.ai.AiClient
import dev.restudio.data.ai.AiConfigurable
import dev.restudio.data.ai.AiRequest
import dev.restudio.data.ai.AiSettings
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.ConnectionType
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataPasswords
import dev.restudio.data.model.DataSessions
import dev.restudio.data.ui.ConnectionDecor
import dev.restudio.data.ui.ConnectionDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Component
import java.awt.event.ActionEvent
import java.util.UUID
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/** Adds the found connections to Databases. Nothing is saved before the user confirms a dialog. */
object ConnectionImport {
  /** Opens the connection dialog with the found values, so the user can test and change them. */
  fun addOne(project: Project, found: FoundConnection) {
    val config = prepare(project, found, names())
    val dialog = ConnectionDialog(project, config, found.password)
    if (!dialog.showAndGet()) return
    save(project, listOf(New(config, dialog.password.ifEmpty { null }, found)))
    val sshSecret = dialog.sshSecret.ifEmpty { null }
    val proxyPassword = dialog.proxyPassword.ifEmpty { null }
    if (sshSecret == null && proxyPassword == null) return
    DataSessions.getInstance(project).scope.launch(Dispatchers.IO) {
      DataPasswords.setSsh(config.id, sshSecret)
      DataPasswords.setProxy(config.id, proxyPassword)
    }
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
    dialog.checkServers()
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

/**
 * The list of the found connections. The user selects the ones to add and can change their names and environments.
 *
 * [checkServers] fills the Status column in the background. A server that does not answer loses its check mark, but the
 * user can set it again. The AI gets the list only when the user presses the button.
 */
class ImportConnectionsDialog(
  private val project: Project,
  private val all: List<ProjectConnection>,
  private val check: (ConnectionConfig) -> Reachability = ReachabilityCheck::check,
  private val ask: (AiRequest, () -> Boolean) -> String = { request, cancelled -> AiClient.fromSettings().complete(request, cancelled) },
) : DialogWrapper(project) {
  private val wanted = BooleanArray(all.size) { !all[it].isExample && all[it].found.note != FoundNote.NOT_PUBLISHED }
  private val chosen = wanted.copyOf()
  /** The rows whose check mark the user changed. The check of the servers does not change them. */
  private val chosenByUser = BooleanArray(all.size)
  private val names = Array(all.size) { all[it].found.config.name }
  private val types = Array(all.size) { all[it].found.config.connectionType }
  private val typesByUser = BooleanArray(all.size)
  private val reasons = arrayOfNulls<String>(all.size)
  /** Null while the check runs. */
  private val states = arrayOfNulls<Reachability>(all.size)
  private var checks: Job? = null
  private var question: Job? = null

  internal val model: AbstractTableModel = object : AbstractTableModel() {
    override fun getRowCount() = all.size
    override fun getColumnCount() = COLUMNS.size
    override fun getColumnName(column: Int): String = if (column == CHOSEN) "" else DataBundle.message(COLUMNS[column])
    override fun getColumnClass(column: Int): Class<*> = when (column) {
      CHOSEN -> Boolean::class.javaObjectType
      TYPE -> ConnectionType::class.java
      else -> String::class.java
    }

    override fun isCellEditable(row: Int, column: Int) = column == CHOSEN || column == NAME || column == TYPE
    override fun getValueAt(row: Int, column: Int): Any = all[row].let { one ->
      when (column) {
        CHOSEN -> chosen[row]
        NAME -> names[row]
        KIND -> one.found.config.kind.displayName
        TYPE -> types[row]
        ADDRESS -> one.found.config.location()
        STATUS -> DataBundle.message("discover.status." + (states[row]?.name?.lowercase() ?: "checking"))
        USER -> one.found.config.user
        PASSWORD -> if (one.found.password != null) DataBundle.message("discover.password.found") else ""
        PLACE -> one.place
        else -> when (one.found.note) {
          FoundNote.NONE -> ""
          FoundNote.NOT_PUBLISHED -> DataBundle.message("discover.note.not.published")
          FoundNote.CONTAINER_HOST -> DataBundle.message("discover.note.container")
        }
      }
    }

    override fun setValueAt(value: Any?, row: Int, column: Int) {
      when (column) {
        CHOSEN -> {
          chosen[row] = value == true
          chosenByUser[row] = true
        }
        NAME -> names[row] = value?.toString()?.trim()?.ifEmpty { null } ?: return
        TYPE -> {
          types[row] = value as? ConnectionType ?: return
          typesByUser[row] = true
          reasons[row] = null
        }
      }
      fireTableCellUpdated(row, column)
      updateAdd()
    }
  }

  /** The selected connections with their environments, and their names. */
  val selected: List<Pair<FoundConnection, String>> get() = all.indices.filter { chosen[it] }.map { all[it].found.withType(types[it]) to names[it] }

  private val table = object : JBTable(model) {
    // The long paths and addresses do not fit.
    override fun getToolTipText(event: java.awt.event.MouseEvent): String? {
      val row = rowAtPoint(event.point)
      val column = columnAtPoint(event.point)
      return when {
        row < 0 || column < 1 -> null
        column == TYPE -> reasons[row]
        column == STATUS -> states[row]?.let { DataBundle.message("discover.status.${it.name.lowercase()}.tip") }
        else -> getValueAt(row, column).toString().ifEmpty { null }
      }
    }
  }
  private val hint = JBLabel(DataBundle.message("discover.hint"))

  private val checkAction = object : DialogWrapperAction(DataBundle.message("discover.check.again")) {
    override fun doAction(e: ActionEvent) = checkServers()
  }
  private val aiAction = object : DialogWrapperAction(DataBundle.message("discover.ai")) {
    init {
      putValue(SMALL_ICON, AllIcons.Actions.Lightning)
      putValue(SHORT_DESCRIPTION, DataBundle.message("discover.ai.description"))
    }

    override fun doAction(e: ActionEvent) {
      if (!AiSettings.enabled) ShowSettingsUtil.getInstance().showSettingsDialog(project, AiConfigurable::class.java)
      if (AiSettings.enabled) findEnvironments()
    }
  }

  init {
    title = DataBundle.message("discover.title")
    setOKButtonText(DataBundle.message("discover.add"))
    table.putClientProperty("terminateEditOnFocusLost", true)
    for ((column, width) in WIDTHS.withIndex()) table.columnModel.getColumn(column).preferredWidth = JBUI.scale(width)
    table.columnModel.getColumn(CHOSEN).maxWidth = JBUI.scale(WIDTHS[CHOSEN])
    val typeCells = object : ComboBoxTableRenderer<ConnectionType>(ConnectionType.entries.toTypedArray()) {
      override fun getTextFor(value: ConnectionType): String = ConnectionDecor.typeName(value)
    }
    table.columnModel.getColumn(TYPE).cellRenderer = typeCells
    table.columnModel.getColumn(TYPE).cellEditor = typeCells
    table.columnModel.getColumn(STATUS).cellRenderer = StatusRenderer()
    init()
    updateAdd()
  }

  /** Checks all servers in the background, some at the same time. */
  internal fun checkServers() {
    checks?.cancel()
    states.fill(null)
    checkAction.isEnabled = false
    model.fireTableRowsUpdated(0, all.size - 1)
    val limit = Semaphore(PARALLEL_CHECKS)
    checks = DataSessions.getInstance(project).scope.launch {
      for (row in all.indices) launch {
        val state = limit.withPermit { withContext(Dispatchers.IO) { check(all[row].found.config) } }
        onUi { show(row, state) }
      }
    }.also { job -> job.invokeOnCompletion { if (it == null) DataSessions.getInstance(project).scope.launch { onUi { checkAction.isEnabled = true } } } }
  }

  private fun show(row: Int, state: Reachability) {
    states[row] = state
    if (!chosenByUser[row]) chosen[row] = wanted[row] && !state.isUnreachable
    model.fireTableRowsUpdated(row, row)
    updateAdd()
  }

  /** Asks the AI for the environments. It does not change a row of the user, and it does not remove PROD. */
  internal fun findEnvironments() {
    aiAction.isEnabled = false
    hint.text = DataBundle.message("discover.ai.progress")
    question = DataSessions.getInstance(project).scope.launch {
      try {
        val job = currentCoroutineContext().job
        val found = withContext(Dispatchers.IO) { EnvironmentPrompt.read(ask(EnvironmentPrompt.request(all)) { !job.isActive }, all.size) }
        onUi {
          var changed = 0
          for ((row, environment) in found) {
            if (typesByUser[row] || environment.type == ConnectionType.NONE || types[row] == ConnectionType.PROD && environment.type != ConnectionType.PROD) continue
            if (types[row] != environment.type) changed++
            types[row] = environment.type
            reasons[row] = environment.reason.ifEmpty { null }
          }
          model.fireTableRowsUpdated(0, all.size - 1)
          hint.text = DataBundle.message("discover.ai.done", changed)
        }
      }
      catch (e: CancellationException) {
        throw e
      }
      catch (e: Exception) {
        onUi { hint.text = DataBundle.message("discover.ai.failed", e.message ?: e.javaClass.simpleName) }
      }
      onUi { aiAction.isEnabled = true }
    }
  }

  /** The dialog is modal, so a change of its table must run in any modality. */
  private suspend fun onUi(block: () -> Unit) = withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
    if (!isDisposed) block()
  }

  private fun updateAdd() {
    isOKActionEnabled = chosen.any { it }
  }

  override fun createLeftSideActions(): Array<Action> = arrayOf(aiAction, checkAction)

  override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
    add(hint, BorderLayout.NORTH)
    add(ScrollPaneFactory.createScrollPane(table), BorderLayout.CENTER)
    preferredSize = JBUI.size(WIDTHS.sum(), (90 + 24 * all.size).coerceIn(220, 520))
  }

  override fun getPreferredFocusedComponent(): JComponent = table
  override fun getDimensionServiceKey(): String = "ReStudio.Data.ImportConnections"

  override fun doOKAction() {
    if (table.isEditing) table.cellEditor.stopCellEditing()
    super.doOKAction()
  }

  override fun dispose() {
    checks?.cancel()
    question?.cancel()
    super.dispose()
  }

  private inner class StatusRenderer : DefaultTableCellRenderer() {
    override fun getTableCellRendererComponent(table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int): Component =
      super.getTableCellRendererComponent(table, value, isSelected, false, row, column).also {
        val state = states[row]
        if (!isSelected) it.foreground = when {
          state == Reachability.REACHABLE -> REACHABLE_COLOR
          state != null && state.isUnreachable -> NamedColorUtil.getErrorForeground()
          else -> NamedColorUtil.getInactiveTextColor()
        }
      }
  }

  internal companion object {
    const val CHOSEN: Int = 0
    const val NAME: Int = 1
    const val KIND: Int = 2
    const val TYPE: Int = 3
    const val ADDRESS: Int = 4
    const val STATUS: Int = 5
    const val USER: Int = 6
    const val PASSWORD: Int = 7
    const val PLACE: Int = 8
    private const val PARALLEL_CHECKS = 16
    private val REACHABLE_COLOR = JBColor.namedColor("Label.successForeground", JBColor(0x368746, 0x5FAD65))
    private val COLUMNS = listOf("", "discover.column.name", "discover.column.kind", "dialog.environment", "discover.column.address", "discover.column.status", "discover.column.user", "discover.column.password", "discover.column.place", "discover.column.note")
    private val WIDTHS = listOf(32, 110, 120, 100, 220, 110, 80, 80, 200, 160)
  }
}
