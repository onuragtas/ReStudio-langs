package dev.restudio.data.consul

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffDialogHints
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.history.LocalHistory
import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.command.UndoConfirmationPolicy
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.wm.StatusBar
import com.intellij.platform.ide.progress.runWithModalProgressBlocking
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.ui.BooleanTableCellRenderer
import com.intellij.ui.ComboboxSpeedSearch
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.discover.EnvironmentWords
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.ConnectionType
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.DataSessions
import dev.restudio.data.ui.DataExplorer
import dev.restudio.data.ui.TreeBulk
import dev.restudio.data.ui.textRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.event.ActionEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.table.AbstractTableModel
import kotlin.io.path.isRegularFile

/**
 * An environment of a project in one Consul server. A company can have one server for all environments, or one for each
 * of them, so the connection is a part of the environment.
 */
data class ConsulEnvironment(val connectionId: String, val connectionName: String, val name: String, val production: Boolean) {
  override fun toString(): String = "$name · $connectionName"
}

/** The files of all the Consul connections, and the connections that did not answer with their errors. */
class ConsulCatalog(private val files: Map<ConnectionConfig, Set<Pair<String, String>>>, val errors: List<String>) {
  val projects: List<String> = files.values.flatMap { list -> list.map { it.first } }.distinct().sorted()

  fun environments(project: String): List<ConsulEnvironment> = files.flatMap { (config, list) ->
    list.filter { it.first == project }.map { (_, name) ->
      val production = EnvironmentWords.of(name).let { if (it == ConnectionType.NONE) config.connectionType else it } == ConnectionType.PROD
      ConsulEnvironment(config.id, config.name, name, production)
    }
  }.sortedWith(compareBy({ it.production }, { it.name }, { it.connectionName }))

  companion object {
    suspend fun load(project: Project): ConsulCatalog {
      val files = LinkedHashMap<ConnectionConfig, Set<Pair<String, String>>>()
      val errors = mutableListOf<String>()
      for (config in DataConnections.getInstance().all.filter { it.kind == DataKind.CONSUL }) {
        runCatching { DataSessions.getInstance(project).use(config.id) { it.consul()!!.keys("") } }
          .onSuccess { keys -> files[config] = keys.mapNotNull(ConsulLayout::parse).mapTo(LinkedHashSet()) { it.project to it.environment } }
          .onFailure { errors += "${config.name}: ${it.message ?: it.javaClass.simpleName}" }
      }
      return ConsulCatalog(files, errors)
    }
  }
}

/** The state of a project file before the apply. */
enum class FileChange { NEW, CHANGED, SAME }

/** One file of the environment, with its [target] in the project. */
class EnvironmentFile(val path: String, val target: Path, val content: ByteArray) {
  /** The file content, or null for a new file. */
  val old: ByteArray? = target.takeIf { it.isRegularFile() }?.let(Files::readAllBytes)
  val change: FileChange = when {
    old == null -> FileChange.NEW
    // The line ends of the project stay, so they are no change.
    text(old) == text(content) -> FileChange.SAME
    else -> FileChange.CHANGED
  }
  var selected: Boolean = change != FileChange.SAME

  /** True when the content is not a text, so the apply writes the bytes. */
  val isBinary: Boolean get() = content.any { it == 0.toByte() }

  companion object {
    fun text(bytes: ByteArray): String = StringUtil.convertLineSeparators(bytes.decodeToString().removePrefix("﻿"))
  }
}

/** Writes the files of an environment into the project. */
object EnvironmentWriter {
  /** Writes [files] as one command, so one Undo takes it back. Local History gets a label too. Call it on the EDT. */
  fun write(project: Project, environment: String, files: List<EnvironmentFile>) {
    val name = DataBundle.message("consul.apply.command", environment)
    LocalHistory.getInstance().putSystemLabel(project, name)
    WriteCommandAction.writeCommandAction(project).withName(name).withGlobalUndo().withUndoConfirmationPolicy(UndoConfirmationPolicy.REQUEST_CONFIRMATION)
      .run<java.io.IOException> { files.forEach(::write) }
  }

  private fun write(file: EnvironmentFile) {
    val folder = VfsUtil.createDirectoryIfMissing(file.target.parent.toString())
                 ?: throw java.io.IOException(DataBundle.message("consul.apply.error.folder", file.target.parent))
    val name = file.target.fileName.toString()
    val existing = folder.findChild(name)
    val target = existing ?: folder.createChildData(this, name)
    // A new file gets the bytes of Consul. An open file changes through its document, which keeps its line ends.
    val document = if (file.isBinary || existing == null) null else FileDocumentManager.getInstance().getDocument(target)
    if (document == null) {
      target.setBinaryContent(file.content)
      return
    }
    document.setText(EnvironmentFile.text(file.content))
    FileDocumentManager.getInstance().saveDocument(document)
  }
}

/** Writes the configuration files of one environment from Consul into the project. */
class ApplyEnvironmentAction(private val explorer: DataExplorer) :
  DumbAwareAction(DataBundle.message("consul.apply.action"), DataBundle.message("consul.apply.description"), AllIcons.Actions.Download) {
  override fun getActionUpdateThread() = ActionUpdateThread.EDT

  override fun update(e: AnActionEvent) {
    e.presentation.isEnabledAndVisible = explorer.selection()?.first?.kind == DataKind.CONSUL
  }

  override fun actionPerformed(e: AnActionEvent) {
    val (config, node, _) = explorer.selection() ?: return
    val project = explorer.project
    val catalog = runWithModalProgressBlocking(project, DataBundle.message("consul.apply.load")) { ConsulCatalog.load(project) }
    if (catalog.projects.isEmpty()) {
      val text = if (catalog.errors.isEmpty()) DataBundle.message("consul.apply.none") else TreeBulk.list(catalog.errors)
      Messages.showErrorDialog(project, text, DataBundle.message("consul.apply.title"))
      return
    }
    val selected = (node?.path?.get(ConsulSession.KEY) ?: node?.path?.get(ConsulSession.PREFIX)).orEmpty().trimEnd('/')
    ApplyEnvironmentDialog(project, catalog, config.id, selected).show()
  }
}

/**
 * Selects the project in Consul, the environment and the folder, and shows what changes. [selected] is the path of the
 * tree row in the connection [connectionId]. The IDE keeps the choices for the next time.
 */
class ApplyEnvironmentDialog(
  private val project: Project,
  private val catalog: ConsulCatalog,
  connectionId: String,
  selected: String,
) : DialogWrapper(project) {
  private val properties = PropertiesComponent.getInstance(project)
  private val base: String = project.basePath.orEmpty()
  private val projectBox = ComboBox(catalog.projects.toTypedArray())
  private val environmentBox = ComboBox<ConsulEnvironment>()
  private val folderField = TextFieldWithBrowseButton()
  private val warning = JBLabel().apply { foreground = JBColor.RED; isVisible = false }
  private val model = FilesModel()
  private val table = JBTable(model)

  /** The content of the environment in the box, by the path in the project. */
  private var content: Map<String, ByteArray>? = null
  private var job: Job? = null
  private var gitJob: Job? = null

  /** True after the user or the last apply set the folder. The dialog then does not look for a better one. */
  private var folderIsSet = false
  private var settingFolder = false

  init {
    title = DataBundle.message("consul.apply.title")
    setOKButtonText(DataBundle.message("consul.apply.button"))
    ComboboxSpeedSearch.installSpeedSearch(projectBox) { it }
    environmentBox.renderer = textRenderer(DataBundle.message("consul.apply.environment.none")) { it.toString() }
    folderField.addBrowseFolderListener(project, FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle(DataBundle.message("consul.apply.folder.title")))
    val saved = properties.getValue(FOLDER_KEY)?.let { if (it.isEmpty()) base else "$base/$it" }?.takeIf { Files.isDirectory(Path.of(it)) }
    folderIsSet = saved != null
    folderField.text = saved ?: base
    val fromTree = catalog.projects.firstOrNull { selected == it || selected.startsWith("$it/") }
    val environmentInTree = fromTree?.let { selected.removePrefix(it).trim('/').substringBefore('/') }
    val names = listOf(project.name, base.substringAfterLast('/'))
    projectBox.selectedItem = fromTree ?: properties.getValue(PROJECT_KEY)?.takeIf { it in catalog.projects }
                              ?: ConsulLayout.guess(catalog.projects, names) ?: catalog.projects.first()
    fillEnvironments()
    // The row of the tree wins, then the last environment, then an environment of the selected connection.
    val all = catalog.environments(projectBox.selectedItem as String)
    val last = properties.getValue(ENVIRONMENT_KEY)
    environmentBox.selectedItem = all.firstOrNull { it.connectionId == connectionId && it.name == environmentInTree }
                                  ?: all.firstOrNull { "${it.connectionId}\t${it.name}" == last }
                                  ?: all.firstOrNull { it.connectionId == connectionId && !it.production } ?: all.firstOrNull()
    projectBox.addActionListener { fillEnvironments() }
    environmentBox.addActionListener { load() }
    folderField.textField.document.addDocumentListener(object : DocumentAdapter() {
      override fun textChanged(e: javax.swing.event.DocumentEvent) {
        if (settingFolder) return
        folderIsSet = true
        showFiles()
      }
    })
    table.emptyText.text = DataBundle.message("consul.apply.files.none")
    table.columnModel.getColumn(0).apply { maxWidth = JBUI.scale(30); cellRenderer = BooleanTableCellRenderer() }
    table.columnModel.getColumn(2).apply { preferredWidth = JBUI.scale(110); maxWidth = JBUI.scale(160) }
    table.addMouseListener(object : MouseAdapter() {
      override fun mouseClicked(e: MouseEvent) {
        if (e.clickCount == 2 && table.columnAtPoint(e.point) != 0) showDiff()
      }
    })
    init()
    load()
  }

  override fun createCenterPanel(): JComponent = panel {
    if (catalog.errors.isNotEmpty()) row { comment(DataBundle.message("consul.apply.unreachable", StringUtil.escapeXmlEntities(catalog.errors.joinToString("; ")))) }
    row(DataBundle.message("consul.apply.project")) { cell(projectBox).align(AlignX.FILL) }
    row(DataBundle.message("consul.apply.environment")) { cell(environmentBox).align(AlignX.FILL).focused() }
    row(DataBundle.message("consul.apply.folder")) { cell(folderField).align(AlignX.FILL) }
    row { cell(JBScrollPane(table)).align(Align.FILL) }.resizableRow()
    row { cell(warning) }
  }.apply { preferredSize = JBUI.size(640, 400) }

  override fun createLeftSideActions(): Array<Action> = arrayOf(object : AbstractAction(DataBundle.message("consul.apply.diff")) {
    override fun actionPerformed(e: ActionEvent) = showDiff()
  })

  private fun fillEnvironments() {
    val before = environmentBox.selectedItem as? ConsulEnvironment
    val all = catalog.environments(projectBox.selectedItem as String)
    environmentBox.model = javax.swing.DefaultComboBoxModel(all.toTypedArray())
    environmentBox.selectedItem = all.firstOrNull { it == before } ?: all.firstOrNull { !it.production } ?: all.firstOrNull()
    if (isShowing) load()
  }

  /** Reads the files of the selected environment in the background. */
  private fun load() {
    job?.cancel()
    content = null
    showFiles()
    val environment = environmentBox.selectedItem as? ConsulEnvironment ?: return
    val prefix = ConsulLayout.prefix(projectBox.selectedItem as String, environment.name)
    val sessions = DataSessions.getInstance(project)
    table.setPaintBusy(true)
    job = sessions.scope.launch {
      val result = runCatching {
        val values = sessions.use(environment.connectionId) { it.consul()!!.values(prefix) }
        values.mapNotNull { (key, value) -> ConsulLayout.parse(key)?.let { it.path to value } }.toMap()
      }
      val folder = result.getOrNull()?.takeIf { !folderIsSet }?.let { findFolder(it.keys) }
      withContext(Dispatchers.EDT + ModalityState.stateForComponent(table).asContextElement()) {
        if (isDisposed || environmentBox.selectedItem != environment) return@withContext
        table.setPaintBusy(false)
        result.onFailure { if (it !is kotlinx.coroutines.CancellationException) setErrorText(it.message ?: it.javaClass.simpleName) }
        result.onSuccess {
          setErrorText(null)
          content = it
          if (folder != null && !folderIsSet) {
            settingFolder = true
            folderField.text = folder
            settingFolder = false
          }
          showFiles()
        }
      }
    }
  }

  private suspend fun findFolder(paths: Set<String>): String {
    val names = paths.map { it.substringAfterLast('/') }.toSet()
    val existing = smartReadAction(project) {
      names.flatMap { FilenameIndex.getVirtualFilesByName(it, GlobalSearchScope.projectScope(project)) }.map { it.path }
    }
    return ConsulLayout.targetFolder(base, paths, existing)
  }

  private fun folder(): Path? = runCatching { Path.of(folderField.text.trim()) }.getOrNull()?.takeIf { it.isAbsolute }

  private fun showFiles() {
    val folder = folder()
    val files = if (folder == null) emptyList() else content.orEmpty().toSortedMap().map { (path, bytes) -> EnvironmentFile(path, folder.resolve(path), bytes) }
    model.files = files
    isOKActionEnabled = files.any { it.selected }
    showWarning(emptyList())
    gitJob?.cancel()
    val changed = files.filter { it.change != FileChange.SAME }.map { it.path }
    if (folder == null || changed.isEmpty()) return
    gitJob = DataSessions.getInstance(project).scope.launch(Dispatchers.IO) {
      val open = GitIgnore.notIgnored(folder, changed)
      withContext(Dispatchers.EDT + ModalityState.stateForComponent(table).asContextElement()) {
        if (!isDisposed && model.files === files) showWarning(open)
      }
    }
  }

  /** Warns about a production environment, and about the files in [forGit] that a commit can take. */
  private fun showWarning(forGit: List<String>) {
    val lines = listOfNotNull(
      DataBundle.message("consul.apply.warning.production").takeIf { (environmentBox.selectedItem as? ConsulEnvironment)?.production == true },
      forGit.takeIf { it.isNotEmpty() }?.let { DataBundle.message("consul.apply.warning.vcs", it.take(3).joinToString() + if (it.size > 3) ", …" else "") },
    )
    warning.text = if (lines.isEmpty()) "" else "<html>" + lines.joinToString("<br>") { StringUtil.escapeXmlEntities(it) } + "</html>"
    warning.isVisible = lines.isNotEmpty()
  }

  private fun showDiff() {
    val file = model.files.getOrNull(table.selectedRow) ?: model.files.firstOrNull { it.change == FileChange.CHANGED } ?: model.files.firstOrNull() ?: return
    if (file.isBinary) return
    val type = FileTypeManager.getInstance().getFileTypeByFileName(file.target.fileName.toString())
    val contents = DiffContentFactory.getInstance()
    val request = SimpleDiffRequest(file.path,
                                    contents.create(project, EnvironmentFile.text(file.old ?: ByteArray(0)), type),
                                    contents.create(project, EnvironmentFile.text(file.content), type),
                                    DataBundle.message("consul.apply.diff.project"), environmentBox.selectedItem?.toString().orEmpty())
    DiffManager.getInstance().showDiff(project, request, DiffDialogHints.MODAL)
  }

  override fun doValidate(): ValidationInfo? =
    if (folder()?.let { Files.isDirectory(it) } != true) ValidationInfo(DataBundle.message("consul.apply.error.folder", folderField.text), folderField) else null

  override fun doOKAction() {
    val environment = environmentBox.selectedItem as? ConsulEnvironment ?: return
    val files = model.files.filter { it.selected }
    val folder = folder() ?: return
    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(folder)
    val result = runCatching { EnvironmentWriter.write(project, environment.toString(), files) }
    result.onFailure {
      Messages.showErrorDialog(project, it.message ?: it.javaClass.simpleName, title)
      showFiles()
      return
    }
    properties.setValue(PROJECT_KEY, projectBox.selectedItem as String)
    properties.setValue(ENVIRONMENT_KEY, "${environment.connectionId}\t${environment.name}")
    val path = folder.toString().replace('\\', '/').trimEnd('/')
    if (path == base || path.startsWith("$base/")) properties.setValue(FOLDER_KEY, path.removePrefix(base).removePrefix("/"), null)
    StatusBar.Info.set(DataBundle.message("consul.apply.done", environment.toString(), files.size), project)
    super.doOKAction()
  }

  override fun getDimensionServiceKey(): String = "ReStudio.Data.ApplyEnvironment"

  override fun dispose() {
    job?.cancel()
    gitJob?.cancel()
    super.dispose()
  }

  private inner class FilesModel : AbstractTableModel() {
    var files: List<EnvironmentFile> = emptyList()
      set(value) {
        field = value
        fireTableDataChanged()
      }

    override fun getRowCount() = files.size
    override fun getColumnCount() = 3
    override fun getColumnName(column: Int): String = when (column) {
      0 -> ""
      1 -> DataBundle.message("consul.apply.column.file")
      else -> DataBundle.message("consul.apply.column.change")
    }

    override fun getColumnClass(column: Int): Class<*> = if (column == 0) Boolean::class.javaObjectType else String::class.java
    override fun isCellEditable(row: Int, column: Int) = column == 0 && files[row].change != FileChange.SAME
    override fun getValueAt(row: Int, column: Int): Any = when (column) {
      0 -> files[row].selected
      1 -> files[row].path
      else -> DataBundle.message("consul.apply.change." + files[row].change.name.lowercase())
    }

    override fun setValueAt(value: Any?, row: Int, column: Int) {
      files[row].selected = value == true
      isOKActionEnabled = files.any { it.selected }
    }
  }

  private companion object {
    const val PROJECT_KEY = "restudio.data.consul.project"
    const val ENVIRONMENT_KEY = "restudio.data.consul.environment"
    const val FOLDER_KEY = "restudio.data.consul.folder"
  }
}
