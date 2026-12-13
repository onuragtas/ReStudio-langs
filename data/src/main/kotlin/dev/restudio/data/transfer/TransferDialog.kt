package dev.restudio.data.transfer

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import dev.restudio.data.DataBundle
import dev.restudio.data.api.NodeKind
import dev.restudio.data.grid.SqlTextDialog
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataConnector
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.DataPasswords
import dev.restudio.data.model.DataSessions
import dev.restudio.data.mongo.MongoSession
import dev.restudio.data.redis.RedisSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JComponent

/** What the user selected in the tree for a transfer: the connection, the schema or database, and the objects. */
data class TransferSource(
  val config: ConnectionConfig,
  val path: Map<String, String>,
  val objects: List<String>,
  val pattern: String = "",
)

/**
 * The "Copy To" dialog: the target connection and schema, and the options of the copy. [spec] gives the settings after
 * OK. [saveName] is the name of the task to save, or null.
 */
class TransferDialog(private val project: Project, private val source: TransferSource) : DialogWrapper(project) {
  private val family = Transfers.family(source.config.kind)
  private val targets = DataConnections.getInstance().all.filter { Transfers.compatible(source.config.kind, it.kind) }
  private val targetBox = ComboBox(targets.toTypedArray()).apply {
    renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: ConnectionConfig -> "${it.name}  (${it.kind.displayName})" }
    selectedItem = targets.firstOrNull { it.id != source.config.id } ?: targets.firstOrNull()
  }

  /** The schemas or databases of the target, by name. A name that the user types is a new schema or database. */
  private var containers: Map<String, Map<String, String>> = emptyMap()
  private val containerBox = ComboBox<String>().apply { isEditable = true }
  private val createBox = JBCheckBox(DataBundle.message("transfer.option.create"), true)
  private val dropBox = JBCheckBox(DataBundle.message("transfer.option.drop"), false)
  private val modeBox = ComboBox(LoadMode.entries.toTypedArray()).apply {
    renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: LoadMode -> DataBundle.message("transfer.mode.${it.name.lowercase()}") }
  }
  private val errorBox = ComboBox(ErrorMode.entries.toTypedArray()).apply {
    renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: ErrorMode -> DataBundle.message("transfer.error.mode.${it.name.lowercase()}") }
  }
  private val batchField = JBTextField(TransferSpec.DEFAULT_BATCH.toString(), 6)
  private val patternField = JBTextField(source.pattern)
  private val replaceBox = JBCheckBox(DataBundle.message("transfer.option.replace"), false)
  private val moveBox = JBCheckBox(DataBundle.message("transfer.option.move"), false)
  private val newNameField = JBTextField(source.objects.singleOrNull().orEmpty())
  private val saveBox = JBCheckBox(DataBundle.message("transfer.option.save"), false)
  private val saveField = JBTextField()

  val saveName: String? get() = saveField.text.trim().takeIf { saveBox.isSelected && it.isNotEmpty() }

  init {
    title = DataBundle.message("transfer.title", source.config.name)
    setOKButtonText(DataBundle.message("transfer.run"))
    targetBox.addActionListener { loadContainers() }
    newNameField.isEnabled = source.objects.size == 1
    saveField.isEnabled = false
    saveBox.addActionListener { saveField.isEnabled = saveBox.isSelected }
    init()
    loadContainers()
  }

  override fun createCenterPanel(): JComponent = panel {
    row(DataBundle.message("transfer.source")) { label(sourceText()) }
    row(DataBundle.message("transfer.target")) { cell(targetBox).align(AlignX.FILL) }
    row(DataBundle.message("transfer.target.container")) { cell(containerBox).align(AlignX.FILL).comment(DataBundle.message("transfer.target.container.comment")) }
    if (family == Transfers.Family.REDIS) {
      if (source.objects.isEmpty()) row(DataBundle.message("transfer.pattern")) { cell(patternField).align(AlignX.FILL) }
      row(DataBundle.message("transfer.new.name")) { cell(newNameField).align(AlignX.FILL) }
      row { cell(replaceBox) }
      row { cell(moveBox) }
    }
    else {
      row { cell(createBox) }
      row { cell(dropBox) }
      row(DataBundle.message("transfer.mode")) { cell(modeBox) }
      row(DataBundle.message("transfer.batch")) { cell(batchField) }
      row(DataBundle.message("transfer.on.error")) { cell(errorBox) }
    }
    row { cell(saveBox); cell(saveField).align(AlignX.FILL) }
  }

  private fun sourceText(): String {
    val what = when {
      source.objects.isNotEmpty() -> source.objects.take(MAX_SHOWN).joinToString() + if (source.objects.size > MAX_SHOWN) " …" else ""
      source.pattern.isNotEmpty() -> source.pattern
      else -> DataBundle.message("transfer.source.all")
    }
    val container = source.path.values.joinToString("/").ifEmpty { null }
    return listOfNotNull(source.config.name, container, what).joinToString(" / ")
  }

  private val target: ConnectionConfig? get() = targetBox.selectedItem as? ConnectionConfig

  /** Reads the schemas or databases of the target connection in the background. */
  private fun loadContainers() {
    val config = target ?: return
    containers = emptyMap()
    containerBox.removeAllItems()
    if (config.kind == DataKind.SQLITE) {
      containerBox.isEnabled = false
      return
    }
    containerBox.isEnabled = true
    if (config.kind == DataKind.REDIS) {
      containers = buildMap { (0 until REDIS_DATABASES).forEach { put(it.toString(), mapOf(RedisSession.DB to it.toString())) } }
      containerBox.addItem("")
      containers.keys.forEach(containerBox::addItem)
      containerBox.selectedItem = source.path[RedisSession.DB].orEmpty()
      return
    }
    val sessions = DataSessions.getInstance(project)
    sessions.scope.launch {
      val nodes = runCatching { sessions.use(config.id) { it.children(null) } }.getOrDefault(emptyList())
        .filter { it.kind == NodeKind.SCHEMA || it.kind == NodeKind.DATABASE }
      withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
        if (target?.id != config.id) return@withContext
        containers = nodes.associate { it.name to it.path }
        containerBox.removeAllItems()
        nodes.forEach { containerBox.addItem(it.name) }
        val wanted = source.path.values.lastOrNull()
        containerBox.selectedItem = nodes.firstOrNull { it.name == wanted && config.id != source.config.id }?.name ?: nodes.firstOrNull()?.name
      }
    }
  }

  /** The tree path of the target schema or database. A typed name gets the path of its kind. */
  private fun targetPath(config: ConnectionConfig): Map<String, String> {
    val name = (containerBox.editor.item ?: containerBox.selectedItem)?.toString()?.trim().orEmpty()
    if (name.isEmpty() || config.kind == DataKind.SQLITE) return emptyMap()
    containers[name]?.let { return it }
    return when (config.kind) {
      DataKind.REDIS -> mapOf(RedisSession.DB to name)
      DataKind.MONGODB -> mapOf(MongoSession.DATABASE to name)
      DataKind.MYSQL -> mapOf(JdbcSession.CATALOG to name)
      else -> mapOf(JdbcSession.SCHEMA to name)
    }
  }

  /** The settings of the dialog. */
  fun spec(): TransferSpec {
    val config = target ?: error("No target")
    val redis = family == Transfers.Family.REDIS
    return TransferSpec(
      sourceId = source.config.id,
      targetId = config.id,
      sourcePath = source.path,
      targetPath = targetPath(config),
      objects = source.objects,
      pattern = if (redis && source.objects.isEmpty()) patternField.text.trim() else source.pattern,
      createTables = createBox.isSelected,
      dropExisting = dropBox.isSelected,
      mode = modeBox.selectedItem as LoadMode,
      batchSize = batchField.text.trim().toIntOrNull()?.coerceIn(1, MAX_BATCH) ?: TransferSpec.DEFAULT_BATCH,
      onError = errorBox.selectedItem as ErrorMode,
      replace = replaceBox.isSelected,
      move = moveBox.isSelected,
      newName = newNameField.text.trim().takeIf { redis && source.objects.size == 1 && it != source.objects.single() }.orEmpty(),
    )
  }

  override fun doValidate(): ValidationInfo? {
    val config = target ?: return ValidationInfo(DataBundle.message("transfer.error.no.connection"), targetBox)
    if (family != Transfers.Family.REDIS && batchField.text.trim().toIntOrNull()?.takeIf { it > 0 } == null) {
      return ValidationInfo(DataBundle.message("transfer.error.batch"), batchField)
    }
    if (saveBox.isSelected && saveField.text.isBlank()) return ValidationInfo(DataBundle.message("transfer.error.save.name"), saveField)
    if (config.id == source.config.id) {
      val spec = spec()
      val sameRedisDb = family == Transfers.Family.REDIS && (spec.targetPath[RedisSession.DB] ?: "") == (source.path[RedisSession.DB] ?: "")
      if (sameRedisDb && spec.newName.isEmpty()) return ValidationInfo(DataBundle.message("transfer.error.same"), containerBox)
      if (family != Transfers.Family.REDIS && spec.targetPath == source.path) return ValidationInfo(DataBundle.message("transfer.error.same"), containerBox)
    }
    return null
  }

  override fun createLeftSideActions(): Array<Action> =
    if (family == Transfers.Family.REDIS) emptyArray()
    else arrayOf(object : AbstractAction(DataBundle.message("transfer.preview")) {
      override fun actionPerformed(e: ActionEvent?) = preview()
    })

  /** Shows the DDL that the copy runs on the target. It reads both connections in the background. */
  private fun preview() {
    if (doValidate() != null) return
    val spec = spec()
    val config = target ?: return
    DataSessions.getInstance(project).scope.launch(Dispatchers.IO) {
      val text = runCatching {
        open(source.config).use { from -> open(config).use { to -> Transfers.preview(spec, from, to) } }
      }.getOrElse { it.message ?: it.javaClass.simpleName }
      withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) { SqlTextDialog(project, DataBundle.message("transfer.preview.title"), text).show() }
    }
  }

  companion object {
    private const val MAX_SHOWN = 5
    private const val MAX_BATCH = 100_000
    private const val REDIS_DATABASES = 16

    /** Opens a session of its own for [config]. A transfer does not hold the shared session of the tree. */
    fun open(config: ConnectionConfig) = DataConnector.connect(config, DataPasswords.get(config.id), DataPasswords.getSsh(config.id))
  }
}
