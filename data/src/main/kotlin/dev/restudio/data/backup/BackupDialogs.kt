package dev.restudio.data.backup

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.COLUMNS_LARGE
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.DataSessions
import dev.restudio.data.transfer.Transfers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.event.ActionEvent
import java.nio.file.Files
import java.nio.file.Path
import java.text.DateFormat
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.DefaultListModel
import javax.swing.JComponent
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent

/** The file names of the backups. */
object BackupFileNames {
  private val KNOWN = listOf(".sql.gz", ".jsonl.gz", ".archive.gz", ".sql", ".jsonl", ".archive", ".dump", ".zip", ".rdb")

  /** The extension of a backup of [kind]: by the native tool when [native] is true, else by the built-in method. */
  fun extension(kind: DataKind, native: Boolean, compress: Boolean): String {
    val gz = if (compress) ".gz" else ""
    return when (kind) {
      DataKind.POSTGRESQL -> if (native) ".dump" else ".sql$gz"
      DataKind.MONGODB -> if (native) ".archive$gz" else ".zip"
      DataKind.REDIS -> if (native) ".rdb" else ".jsonl$gz"
      else -> ".sql$gz"
    }
  }

  /** [file] with the extension [extension] in place of a known backup extension. */
  fun withExtension(file: String, extension: String): String {
    val old = KNOWN.firstOrNull { file.endsWith(it, ignoreCase = true) } ?: return file + extension
    return file.dropLast(old.length) + extension
  }

  /** A new file name in the last backup folder, for example `shop-public-20261213-221500`. */
  fun defaultFile(config: ConnectionConfig, scope: String, extension: String): String {
    val folder = PropertiesComponent.getInstance().getValue(FOLDER_KEY) ?: System.getProperty("user.home")
    val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
    val name = listOf(config.name, scope).filter { it.isNotEmpty() }.joinToString("-").replace(Regex("[^\\w.-]+"), "_")
    return Path.of(folder, "$name-$stamp$extension").toString()
  }

  /** Keeps the folder of [file] for the next backup. */
  fun remember(file: Path) {
    file.parent?.let { PropertiesComponent.getInstance().setValue(FOLDER_KEY, it.toString()) }
  }

  private const val FOLDER_KEY = "restudio.data.backup.folder"
}

private fun methodBox() = ComboBox(BackupMethod.entries.toTypedArray()).apply {
  renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: BackupMethod -> DataBundle.message("backup.method.${it.name.lowercase()}") }
}

/**
 * The backup dialog: the method, the file and the options. It looks for the native tool in the background and checks
 * its version against the server.
 */
class BackupDialog(
  private val project: Project,
  private val config: ConnectionConfig,
  private val path: Map<String, String>,
  private val objects: List<String>,
  private val pattern: String,
) : DialogWrapper(project) {
  private val family = Transfers.family(config.kind)
  private val tool = Backups.backupTool(config.kind)
  private val scope = path.values.lastOrNull().orEmpty()
  private val methodBox = methodBox()
  private val fileField = JBTextField()
  private val contentBox = ComboBox(BackupContent.entries.toTypedArray()).apply {
    renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: BackupContent -> DataBundle.message("backup.content.${it.name.lowercase()}") }
  }
  private val selectedBox = JBCheckBox(DataBundle.message("backup.option.selected", objects.size, objects.take(MAX_SHOWN).joinToString()), objects.isNotEmpty())
  private val compressBox = JBCheckBox(DataBundle.message("backup.option.compress"), false)
  private val toolField = JBTextField(BackupHistory.getInstance().toolPath(config.id))
  private val toolLabel = JBLabel(DataBundle.message("backup.tool.checking")).apply { setAllowAutoWrapping(true) }

  /** True when the native tool is found and fits the server. Null until the check ends. */
  @Volatile
  private var nativeReady: Boolean? = null

  init {
    title = DataBundle.message("backup.title", config.name)
    setOKButtonText(DataBundle.message("backup.run"))
    fileField.text = BackupFileNames.defaultFile(config, scope, BackupFileNames.extension(config.kind, false, false))
    methodBox.addActionListener { updateExtension() }
    compressBox.addActionListener { updateExtension() }
    selectedBox.isEnabled = objects.isNotEmpty()
    init()
    checkTool()
  }

  override fun createCenterPanel(): JComponent = panel {
    row(DataBundle.message("backup.source")) { label(sourceText()) }
    row(DataBundle.message("backup.method")) { cell(methodBox) }
    row(DataBundle.message("backup.file")) {
      cell(fileField).columns(COLUMNS_LARGE).resizableColumn().align(AlignX.FILL)
      button(DataBundle.message("backup.browse")) { browse() }
    }
    if (family == Transfers.Family.SQL) row(DataBundle.message("backup.content")) { cell(contentBox) }
    if (objects.isNotEmpty()) row { cell(selectedBox) }
    row { cell(compressBox).comment(DataBundle.message("backup.option.compress.comment")) }
    if (tool != null) {
      row(DataBundle.message("backup.tool.path")) {
        cell(toolField).columns(COLUMNS_LARGE).resizableColumn().align(AlignX.FILL).comment(DataBundle.message("backup.tool.path.comment", tool.command))
        button(DataBundle.message("backup.browse")) { browseTool(toolField) }
        button(DataBundle.message("backup.tool.check")) { checkTool() }
      }
      row { cell(toolLabel).align(AlignX.FILL) }
    }
  }

  private fun sourceText(): String {
    val what = when {
      objects.isNotEmpty() -> objects.take(MAX_SHOWN).joinToString() + if (objects.size > MAX_SHOWN) " …" else ""
      pattern.isNotEmpty() -> pattern
      else -> DataBundle.message("transfer.source.all")
    }
    return listOfNotNull(config.name, path.values.joinToString("/").ifEmpty { null }, what).joinToString(" / ")
  }

  private fun browse() {
    val file = Path.of(fileField.text.trim().ifEmpty { BackupFileNames.defaultFile(config, scope, "") })
    val descriptor = FileSaverDescriptor(DataBundle.message("backup.file.title"), "")
    val folder = file.parent?.let { LocalFileSystem.getInstance().findFileByNioFile(it) }
    FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project).save(folder, file.fileName.toString())?.let { fileField.text = it.file.path }
  }

  /** Looks for the tool and reads its version and the server version, in the background. */
  private fun checkTool() {
    val tool = tool ?: return
    nativeReady = null
    toolLabel.text = DataBundle.message("backup.tool.checking")
    val override = toolField.text.trim()
    val request = request(BackupMethod.NATIVE)
    val sessions = DataSessions.getInstance(project)
    sessions.scope.launch(Dispatchers.IO) {
      val path = Backups.locator().find(tool, override)
      val version = path?.let { NativeRunner.version(it) }
      val server = runCatching { sessions.use(config.id) { Backups.serverVersion(it) } }.getOrNull()
      val check = VersionChecks.check(tool, version, server)
      val problem = Backups.nativeProblem(request)
      val text = when {
        path == null -> DataBundle.message("backup.tool.missing", tool.command)
        else -> listOfNotNull(
          DataBundle.message("backup.tool.found", path.toString(), version?.toString() ?: "?"),
          server?.let { DataBundle.message("backup.tool.server", it.text) },
          check.message,
          problem,
        ).joinToString("<br>")
      }
      withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
        nativeReady = path != null && check.usable && problem == null
        toolLabel.text = "<html>$text</html>"
        updateExtension()
      }
    }
  }

  /** True when the backup will run with the native tool, as far as the dialog knows. */
  private fun expectNative(): Boolean = when (methodBox.selectedItem as BackupMethod) {
    BackupMethod.NATIVE -> true
    BackupMethod.BUILT_IN -> false
    BackupMethod.AUTO -> config.kind != DataKind.REDIS && nativeReady == true
  }

  private fun updateExtension() {
    val text = fileField.text.trim()
    if (text.isEmpty()) return
    fileField.text = BackupFileNames.withExtension(text, BackupFileNames.extension(config.kind, expectNative(), compressBox.isSelected))
  }

  private fun request(method: BackupMethod) = BackupRequest(
    config = config,
    path = path,
    objects = if (selectedBox.isSelected) objects else emptyList(),
    file = Path.of(fileField.text.trim().ifEmpty { "backup" }),
    method = method,
    content = if (family == Transfers.Family.SQL) contentBox.selectedItem as BackupContent else BackupContent.ALL,
    compress = compressBox.isSelected,
    pattern = if (selectedBox.isSelected) "" else pattern,
    toolPath = toolField.text.trim(),
  )

  /** The settings of the dialog. It also keeps the tool path of the connection. */
  fun request(): BackupRequest {
    BackupHistory.getInstance().setToolPath(config.id, toolField.text)
    return request(methodBox.selectedItem as BackupMethod)
  }

  override fun doValidate(): ValidationInfo? {
    val text = fileField.text.trim()
    if (text.isEmpty()) return ValidationInfo(DataBundle.message("backup.error.file"), fileField)
    val parent = Path.of(text).toAbsolutePath().parent
    if (parent == null || !Files.isDirectory(parent)) return ValidationInfo(DataBundle.message("backup.error.folder"), fileField)
    return null
  }

  companion object {
    private const val MAX_SHOWN = 5

    internal fun browseTool(field: JBTextField) {
      val descriptor = FileChooserDescriptorFactory.createSingleFileOrFolderDescriptor().withTitle(DataBundle.message("backup.tool.path"))
      FileChooser.chooseFile(descriptor, null, null)?.let { field.text = it.path }
    }
  }
}

/** The restore dialog: the file, the method and the options. The target is the tree selection. */
class RestoreDialog(
  project: Project,
  private val config: ConnectionConfig,
  private val path: Map<String, String>,
  file: String = "",
) : DialogWrapper(project) {
  private val methodBox = methodBox()
  private val fileField = JBTextField(file)
  private val formatLabel = JBLabel()
  private val cleanBox = JBCheckBox(DataBundle.message(if (config.kind == DataKind.REDIS) "restore.option.replace" else "restore.option.clean"), false)
  private val singleBox = JBCheckBox(DataBundle.message("restore.option.single"), true)
  private val toolField = JBTextField(BackupHistory.getInstance().toolPath(config.id))

  init {
    title = DataBundle.message("restore.title", config.name)
    setOKButtonText(DataBundle.message("restore.run"))
    fileField.document.addDocumentListener(object : DocumentAdapter() {
      override fun textChanged(e: DocumentEvent) = updateFormat()
    })
    singleBox.isVisible = Transfers.family(config.kind) == Transfers.Family.SQL
    init()
    updateFormat()
  }

  override fun createCenterPanel(): JComponent = panel {
    row(DataBundle.message("restore.target")) { label(listOfNotNull(config.name, path.values.joinToString("/").ifEmpty { null }).joinToString(" / ")) }
    row(DataBundle.message("backup.file")) {
      cell(fileField).columns(COLUMNS_LARGE).resizableColumn().align(AlignX.FILL)
      button(DataBundle.message("backup.browse")) {
        val descriptor = FileChooserDescriptorFactory.singleFile().withTitle(DataBundle.message("restore.file.title"))
        FileChooser.chooseFile(descriptor, null, null)?.let { fileField.text = it.path }
      }
    }
    row { cell(formatLabel) }
    row(DataBundle.message("backup.method")) { cell(methodBox) }
    row { cell(cleanBox) }
    row { cell(singleBox).comment(DataBundle.message("restore.option.single.comment")) }
    row(DataBundle.message("backup.tool.path")) {
      cell(toolField).columns(COLUMNS_LARGE).resizableColumn().align(AlignX.FILL)
      button(DataBundle.message("backup.browse")) { BackupDialog.browseTool(toolField) }
    }
  }

  private fun updateFormat() {
    val file = fileField.text.trim().takeIf { it.isNotEmpty() }?.let { Path.of(it) }
    formatLabel.text = when {
      file == null -> ""
      !Files.isRegularFile(file) -> DataBundle.message("restore.format.none")
      else -> runCatching { BackupFiles.detect(file) }.map { format ->
        DataBundle.message("restore.format", DataBundle.message("backup.format.${format.kind.name.lowercase()}"),
                           StringUtil.formatFileSize(Files.size(file)), if (format.gzip) "gzip" else "")
      }.getOrElse { it.message.orEmpty() }
    }
  }

  fun request(): RestoreRequest {
    BackupHistory.getInstance().setToolPath(config.id, toolField.text)
    return RestoreRequest(config, path, Path.of(fileField.text.trim()), methodBox.selectedItem as BackupMethod, cleanBox.isSelected,
                          singleBox.isSelected, toolField.text.trim())
  }

  override fun doValidate(): ValidationInfo? {
    val text = fileField.text.trim()
    if (text.isEmpty() || !Files.isRegularFile(Path.of(text))) return ValidationInfo(DataBundle.message("restore.error.file"), fileField)
    return null
  }
}

/** The backups of one connection. "Restore This" opens the restore dialog for the selected backup. */
class BackupHistoryDialog(project: Project, private val config: ConnectionConfig) : DialogWrapper(project) {
  private val model = DefaultListModel<BackupEntry>()
  private val list = JBList(model).apply {
    selectionMode = ListSelectionModel.SINGLE_SELECTION
    cellRenderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: BackupEntry -> describe(it) }
  }

  /** The backup to restore, after OK. */
  val selected: BackupEntry? get() = list.selectedValue

  init {
    title = DataBundle.message("backup.history.title", config.name)
    setOKButtonText(DataBundle.message("backup.history.restore"))
    reload()
    init()
  }

  private fun reload() {
    model.clear()
    BackupHistory.getInstance().entries(config.id).forEach(model::addElement)
    if (!model.isEmpty) list.selectedIndex = 0
  }

  override fun createCenterPanel(): JComponent = JBScrollPane(list).apply { preferredSize = JBUI.size(640, 280) }

  override fun createLeftSideActions(): Array<Action> = arrayOf(object : AbstractAction(DataBundle.message("backup.history.remove")) {
    override fun actionPerformed(e: ActionEvent?) {
      val entry = list.selectedValue ?: return
      BackupHistory.getInstance().remove(entry)
      reload()
    }
  })

  override fun doValidate(): ValidationInfo? {
    val entry = list.selectedValue ?: return ValidationInfo(DataBundle.message("backup.history.none"), list)
    if (!Files.isRegularFile(Path.of(entry.file))) return ValidationInfo(DataBundle.message("backup.history.missing", entry.file), list)
    return null
  }

  private fun describe(entry: BackupEntry): String {
    val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(entry.time))
    val exists = Files.isRegularFile(Path.of(entry.file))
    return DataBundle.message("backup.history.item", time, entry.file, StringUtil.formatFileSize(entry.size), entry.method,
                              entry.scope.ifEmpty { DataBundle.message("transfer.source.all") }) +
           if (exists) "" else " " + DataBundle.message("backup.history.gone")
  }
}

/** Shows the result and the log of a backup or a restore. */
class BackupLogDialog(project: Project, title: String, private val header: String, private val log: List<String>) : DialogWrapper(project) {
  init {
    this.title = title
    init()
  }

  override fun createCenterPanel(): JComponent = panel {
    row { label(header) }
    row {
      val area = JBTextArea(log.joinToString("\n")).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
      }
      cell(JBScrollPane(area).apply { preferredSize = JBUI.size(640, 300) }).align(AlignX.FILL)
    }
  }

  override fun createActions(): Array<Action> = arrayOf(okAction)
}
