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
import com.intellij.ui.BooleanTableCellRenderer
import com.intellij.ui.ComboboxSpeedSearch
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.TableUtil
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

/** One file of the environment, with its [path] in Consul and its [target] in the project. */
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
 * tree row in the connection [connectionId]. The IDE keeps the choices for the next time, see [ApplyTargets].
 */
class ApplyEnvironmentDialog(
  private val project: Project,
  private val catalog: ConsulCatalog,
  connectionId: String,
  selected: String,
) : DialogWrapper(project) {
  private val properties = PropertiesComponent.getInstance(project)
  private val base: String = project.basePath.orEmpty()
  private val basePath: Path = Path.of(base)
  private val projectBox = ComboBox(catalog.projects.toTypedArray())
  private val environmentBox = ComboBox<ConsulEnvironment>()
  private val folderField = TextFieldWithBrowseButton()
  private val warning = JBLabel().apply { foreground = JBColor.RED; isVisible = false }
  private val model = FilesModel()
  private val table = JBTable(model)

  /** The first load starts before the dialog is on the screen, so the dialog has no modality state of its own yet. */
  private val modality = ModalityState.any().asContextElement()

  /** The content of the environment in the box, by the path in the project. */
  private var content: Map<String, ByteArray>? = null
  private var job: Job? = null
  private var gitJob: Job? = null

  /** The places that the IDE has for the Consul project in the box. */
  private var saved = ApplyTargets()

  /** The places of single files, by the path in Consul. The user can change them in the table. */
  private var places: Map<String, String> = emptyMap()

  /** True after the user or the last apply set the folder. The dialog then does not look for a better one. */
  private var folderIsSet = false
  private var settingFolder = false

  init {
    title = DataBundle.message("consul.apply.title")
    setOKButtonText(DataBundle.message("consul.apply.button"))
    ComboboxSpeedSearch.installSpeedSearch(projectBox) { it }
    environmentBox.renderer = textRenderer(DataBundle.message("consul.apply.environment.none")) { it.toString() }
    folderField.addBrowseFolderListener(project, FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle(DataBundle.message("consul.apply.folder.title")))
    val fromTree = catalog.projects.firstOrNull { selected == it || selected.startsWith("$it/") }
    val environmentInTree = fromTree?.let { selected.removePrefix(it).trim('/').substringBefore('/') }
    val names = listOf(project.name, base.substringAfterLast('/'))
    projectBox.selectedItem = fromTree ?: properties.getValue(PROJECT_KEY)?.takeIf { it in catalog.projects }
                              ?: ConsulLayout.guess(catalog.projects, names) ?: catalog.projects.first()
    loadTargets()
    fillEnvironments()
    // The row of the tree wins, then the last environment, then an environment of the selected connection.
    val all = catalog.environments(projectBox.selectedItem as String)
    val last = properties.getValue(ENVIRONMENT_KEY)
    environmentBox.selectedItem = all.firstOrNull { it.connectionId == connectionId && it.name == environmentInTree }
                                  ?: all.firstOrNull { "${it.connectionId}\t${it.name}" == last }
                                  ?: all.firstOrNull { it.connectionId == connectionId && !it.production } ?: all.firstOrNull()
    projectBox.addActionListener {
      loadTargets()
      fillEnvironments()
    }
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
    table.columnModel.getColumn(CHANGE).apply { preferredWidth = JBUI.scale(80); maxWidth = JBUI.scale(120) }
    table.addMouseListener(object : MouseAdapter() {
      override fun mouseClicked(e: MouseEvent) {
        if (e.clickCount == 2 && table.columnAtPoint(e.point).let { it != 0 && it != TARGET }) showDiff()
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
    row { cell(JBScrollPane(table)).align(Align.FILL).comment(DataBundle.message("consul.apply.files.comment")) }.resizableRow()
    row { cell(warning) }
  }.apply { preferredSize = JBUI.size(760, 440) }

  override fun createLeftSideActions(): Array<Action> = arrayOf(object : AbstractAction(DataBundle.message("consul.apply.diff")) {
    override fun actionPerformed(e: ActionEvent) = showDiff()
  })

  private fun loadTargets() {
    val consulProject = projectBox.selectedItem as String
    saved = ApplyTargets.load(properties, consulProject)
    places = saved.files
    // Version 0.2.26 kept one folder, for the last Consul project only.
    val folder = saved.folder ?: properties.getValue(OLD_FOLDER_KEY)?.takeIf { properties.getValue(PROJECT_KEY) == consulProject }
    folderIsSet = folder != null
    settingFolder = true
    folderField.text = folder?.let { ApplyTargets.resolve(basePath, it) }?.toString() ?: base
    settingFolder = false
  }

  /** The places in the dialog. The folder that the dialog found itself is not a choice of the user. */
  private fun targets(): ApplyTargets =
    ApplyTargets(if (folderIsSet) folder()?.let { ApplyTargets.show(basePath, it) } else null, places)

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
      val folder = result.getOrNull()?.takeIf { !folderIsSet }?.let { files ->
        // The search does not use the index: the IDE cannot always finish its index while a modal dialog is open.
        withContext(Dispatchers.IO) { ConsulLayout.targetFolder(base, files.keys, ConsulLayout.findFiles(Path.of(base), files.keys)) }
      }
      withContext(Dispatchers.EDT + modality) {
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

  private fun folder(): Path? = ApplyTargets.resolve(basePath, folderField.text)

  private fun target(folder: Path, path: String): Path =
    places[path]?.let { ApplyTargets.resolveFile(basePath, it, path.substringAfterLast('/')) } ?: folder.resolve(path)

  /** Sets the place of the file [path]. An empty text gives the usual place in the folder again. */
  private fun setPlace(path: String, text: String) {
    val folder = folder() ?: return
    val target = if (text.isBlank()) null else ApplyTargets.resolveFile(basePath, text, path.substringAfterLast('/')) ?: return
    places = if (target == null || target == folder.resolve(path)) places - path else places + (path to ApplyTargets.show(basePath, target))
    showFiles()
  }

  /** The apply also saves the places, so it can run for a change of them only. */
  private fun updateApply() {
    isOKActionEnabled = content != null && (model.files.any { it.selected } || targets() != saved)
  }

  private fun showFiles() {
    val folder = folder()
    val before = model.files.associateBy { it.target }
    val files = if (folder == null) emptyList() else content.orEmpty().toSortedMap().map { (path, bytes) ->
      val target = target(folder, path)
      // A change of one place keeps the check marks of the other files.
      before[target]?.takeIf { it.path == path && it.content === bytes } ?: EnvironmentFile(path, target, bytes)
    }
    model.files = files
    updateApply()
    showWarning(emptyList())
    gitJob?.cancel()
    val changed = files.filter { it.change != FileChange.SAME }.map { it.target }
    if (changed.isEmpty()) return
    gitJob = DataSessions.getInstance(project).scope.launch(Dispatchers.IO) {
      val open = GitIgnore.notIgnored(changed).map { ApplyTargets.show(basePath, it) }
      withContext(Dispatchers.EDT + modality) {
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

  override fun doValidate(): ValidationInfo? {
    val folder = folder()
    // The apply makes a missing folder, but only in the project: a wrong path outside of it is usually a typing error.
    if (folder == null || !Files.isDirectory(folder) && (Files.exists(folder) || !folder.startsWith(basePath))) {
      return ValidationInfo(DataBundle.message("consul.apply.error.folder", folderField.text), folderField)
    }
    val twice = model.files.filter { it.selected }.groupBy { it.target }.entries.firstOrNull { it.value.size > 1 } ?: return null
    return ValidationInfo(DataBundle.message("consul.apply.error.twice", ApplyTargets.show(basePath, twice.key)), table)
  }

  override fun doOKAction() {
    TableUtil.stopEditing(table)
    if (doValidate() != null) return
    val environment = environmentBox.selectedItem as? ConsulEnvironment ?: return
    val files = model.files.filter { it.selected }
    files.forEach { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(it.target) }
    val result = runCatching { if (files.isNotEmpty()) EnvironmentWriter.write(project, environment.toString(), files) }
    result.onFailure {
      Messages.showErrorDialog(project, it.message ?: it.javaClass.simpleName, title)
      model.files = emptyList()
      showFiles()
      return
    }
    val consulProject = projectBox.selectedItem as String
    // The folder that the dialog found also stays, so the next apply writes the same files.
    ApplyTargets(folder()?.let { ApplyTargets.show(basePath, it) }, places).save(properties, consulProject)
    properties.unsetValue(OLD_FOLDER_KEY)
    properties.setValue(PROJECT_KEY, consulProject)
    properties.setValue(ENVIRONMENT_KEY, "${environment.connectionId}\t${environment.name}")
    if (files.isNotEmpty()) StatusBar.Info.set(DataBundle.message("consul.apply.done", environment.toString(), files.size), project)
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
    override fun getColumnCount() = 4
    override fun getColumnName(column: Int): String = when (column) {
      0 -> ""
      1 -> DataBundle.message("consul.apply.column.file")
      TARGET -> DataBundle.message("consul.apply.column.target")
      else -> DataBundle.message("consul.apply.column.change")
    }

    override fun getColumnClass(column: Int): Class<*> = if (column == 0) Boolean::class.javaObjectType else String::class.java
    override fun isCellEditable(row: Int, column: Int) = column == TARGET || column == 0 && files[row].change != FileChange.SAME
    override fun getValueAt(row: Int, column: Int): Any = when (column) {
      0 -> files[row].selected
      1 -> files[row].path
      TARGET -> ApplyTargets.show(basePath, files[row].target)
      else -> DataBundle.message("consul.apply.change." + files[row].change.name.lowercase())
    }

    override fun setValueAt(value: Any?, row: Int, column: Int) {
      val file = files.getOrNull(row) ?: return
      if (column == TARGET) {
        setPlace(file.path, value?.toString().orEmpty())
        return
      }
      file.selected = value == true
      updateApply()
    }
  }

  private companion object {
    /** The columns of the table. */
    const val TARGET = 2
    const val CHANGE = 3

    const val PROJECT_KEY = "restudio.data.consul.project"
    const val ENVIRONMENT_KEY = "restudio.data.consul.environment"
    const val OLD_FOLDER_KEY = "restudio.data.consul.folder"
  }
}
