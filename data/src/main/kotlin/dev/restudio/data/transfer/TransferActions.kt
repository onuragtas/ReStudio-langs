package dev.restudio.data.transfer

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnections
import dev.restudio.data.mongo.MongoSession
import dev.restudio.data.redis.RedisSession
import dev.restudio.data.schema.DdlGenerator
import dev.restudio.data.schema.SchemaActions
import dev.restudio.data.schema.jdbc
import dev.restudio.data.schema.sqlDialect
import dev.restudio.data.ui.ConnectionDecor
import dev.restudio.data.ui.DataExplorer
import dev.restudio.data.ui.NodeItem
import java.awt.event.ActionEvent
import java.nio.file.Files
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.DefaultListModel
import javax.swing.JComponent
import javax.swing.ListSelectionModel
import javax.swing.tree.DefaultMutableTreeNode

/**
 * The transfer actions of the "Databases" tree: copy to another connection, the saved transfer tasks, the dump of a
 * schema to a SQL file and the load of a SQL file.
 */
object TransferActions {
  fun create(explorer: DataExplorer): List<AnAction> =
    listOf(CopyToAction(explorer), DumpAction(explorer), LoadAction(explorer), TasksAction(explorer))

  /** The action of the tree toolbar that opens the saved transfer tasks. */
  fun tasksAction(explorer: DataExplorer): AnAction = TasksAction(explorer)

  /** The source of a transfer from the tree selection, or null when the selection cannot be a source. */
  internal fun source(explorer: DataExplorer): TransferSource? {
    val (config, node, _) = explorer.selection() ?: return null
    val selected = explorer.tree.selectionPaths.orEmpty()
      .mapNotNull { ((it.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? NodeItem)?.takeIf { item -> item.connectionId == config.id }?.node }
    return when (Transfers.family(config.kind)) {
      Transfers.Family.SQL -> sqlSource(explorer, config, node, selected)
      Transfers.Family.REDIS -> redisSource(config, node, selected)
      Transfers.Family.MONGO -> mongoSource(config, node, selected)
      Transfers.Family.OTHER -> null
    }
  }

  private fun sqlSource(explorer: DataExplorer, config: ConnectionConfig, node: DataNode?, selected: List<DataNode>): TransferSource? {
    val tables = selected.filter { it.kind == NodeKind.TABLE }
    if (tables.isNotEmpty()) {
      val path = schemaPath(config, tables.first().path)
      return TransferSource(config, path, tables.filter { schemaPath(config, it.path) == path }.map { it.path[JdbcSession.TABLE] ?: it.name })
    }
    val folder = node?.kind == NodeKind.FOLDER && node.path[JdbcSession.TYPE] == "TABLE"
    if (node != null && node.kind != NodeKind.SCHEMA && node.kind != NodeKind.DATABASE && !folder) return null
    val path = SchemaActions.context(explorer)?.schemaPath ?: return null
    return TransferSource(config, path, emptyList())
  }

  private fun schemaPath(config: ConnectionConfig, path: Map<String, String>): Map<String, String> = when (config.sqlDialect) {
    JdbcDialect.SQLITE -> emptyMap()
    JdbcDialect.MYSQL -> path.filterKeys { it == JdbcSession.CATALOG }
    else -> path.filterKeys { it == JdbcSession.CATALOG || it == JdbcSession.SCHEMA }
  }

  private fun redisSource(config: ConnectionConfig, node: DataNode?, selected: List<DataNode>): TransferSource? {
    val db = (node?.path?.get(RedisSession.DB)?.takeIf { node.path[RedisSession.DEFAULT] == null })?.let { mapOf(RedisSession.DB to it) }.orEmpty()
    val keys = selected.filter { it.kind == NodeKind.KEY }.mapNotNull { it.path[RedisSession.KEY] }
    return when {
      keys.isNotEmpty() -> TransferSource(config, db, keys)
      node == null || node.kind == NodeKind.DATABASE -> TransferSource(config, db, emptyList(), "*")
      node.kind == NodeKind.FOLDER -> TransferSource(config, db, emptyList(), RedisSession.escapeGlob(node.path[RedisSession.PREFIX].orEmpty()) + "*")
      else -> null
    }
  }

  private fun mongoSource(config: ConnectionConfig, node: DataNode?, selected: List<DataNode>): TransferSource? {
    val collections = selected.filter { it.kind == NodeKind.COLLECTION }
    val database = node?.path?.get(MongoSession.DATABASE) ?: return null
    return when {
      collections.isNotEmpty() -> TransferSource(config, mapOf(MongoSession.DATABASE to database),
                                                 collections.filter { it.path[MongoSession.DATABASE] == database }.map { it.name })
      node.kind == NodeKind.DATABASE -> TransferSource(config, mapOf(MongoSession.DATABASE to database), emptyList())
      else -> null
    }
  }

  private abstract class TreeAction(protected val explorer: DataExplorer, key: String, icon: javax.swing.Icon) :
    DumbAwareAction(DataBundle.message(key), null, icon) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private class CopyToAction(explorer: DataExplorer) : TreeAction(explorer, "transfer.action", AllIcons.Actions.Copy) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabledAndVisible = source(explorer) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
      val source = source(explorer) ?: return
      val dialog = TransferDialog(explorer.project, source)
      if (!dialog.showAndGet()) return
      val spec = dialog.spec()
      dialog.saveName?.let { TransferTasks.getInstance().save(SavedTransfer(it, spec)) }
      start(explorer.project, spec, explorer)
    }
  }

  /** Writes the tables of a schema, or the selected tables, to a SQL file of CREATE TABLE and INSERT statements. */
  private class DumpAction(explorer: DataExplorer) : TreeAction(explorer, "transfer.dump.action", AllIcons.ToolbarDecorator.Export) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabledAndVisible = source(explorer)?.takeIf { Transfers.family(it.config.kind) == Transfers.Family.SQL } != null
    }

    override fun actionPerformed(e: AnActionEvent) {
      val project = explorer.project
      val source = source(explorer) ?: return
      val own = source.config.sqlDialect ?: return
      val names = JdbcDialect.entries.map { DdlGenerator(it).dialectName() }
      val choice = Messages.showEditableChooseDialog(DataBundle.message("transfer.dump.dialect"), DataBundle.message("transfer.dump.title"), null,
                                                     names.toTypedArray(), DdlGenerator(own).dialectName(), null) ?: return
      val dialect = JdbcDialect.entries.getOrNull(names.indexOf(choice)) ?: return
      val descriptor = FileSaverDescriptor(DataBundle.message("transfer.dump.title"), "", "sql")
      val file = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project)
                   .save(source.path.values.lastOrNull() ?: source.config.name)?.file?.toPath() ?: return
      background(project, DataBundle.message("transfer.dump.title"), null) { monitor ->
        TransferDialog.open(source.config).use { session ->
          val jdbc = session.jdbc() ?: error(DataBundle.message("schema.error.sql"))
          Files.newBufferedWriter(file).use { out -> SqlDump(jdbc, source.path, source.objects, dialect).write(out, monitor) }
        }
      }
    }
  }

  /** Runs the statements of a SQL file on the selected SQL connection, for example a file of [DumpAction]. */
  private class LoadAction(explorer: DataExplorer) : TreeAction(explorer, "transfer.load.action", AllIcons.ToolbarDecorator.Import) {
    override fun update(e: AnActionEvent) {
      val selection = explorer.selection()
      e.presentation.isEnabledAndVisible = selection != null && selection.first.sqlDialect != null && selection.second == null
    }

    override fun actionPerformed(e: AnActionEvent) {
      val project = explorer.project
      val config = explorer.selection()?.first ?: return
      val descriptor = FileChooserDescriptorFactory.createSingleFileDescriptor("sql").withTitle(DataBundle.message("transfer.load.title"))
      val file = FileChooser.chooseFile(descriptor, project, null) ?: return
      if (!ConnectionDecor.allowWrite(project, config.id)) return
      val path = file.toNioPath()
      background(project, DataBundle.message("transfer.load.title"), { explorer.refreshConnection(config.id) }) { monitor ->
        TransferDialog.open(config).use { session ->
          val jdbc = session.jdbc() ?: error(DataBundle.message("schema.error.sql"))
          SqlDump.load(jdbc, Files.readString(path), monitor)
        }
      }
    }
  }

  private class TasksAction(explorer: DataExplorer) : TreeAction(explorer, "transfer.tasks.action", AllIcons.Actions.ListFiles) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabledAndVisible = true
    }

    override fun actionPerformed(e: AnActionEvent) {
      TasksDialog(explorer).show()
    }
  }

  /** The saved transfers. Run starts the selected transfer again; Delete removes it. */
  private class TasksDialog(private val explorer: DataExplorer) : DialogWrapper(explorer.project) {
    private val model = DefaultListModel<SavedTransfer>()
    private val list = JBList(model).apply {
      selectionMode = ListSelectionModel.SINGLE_SELECTION
      cellRenderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: SavedTransfer -> describe(it) }
    }

    init {
      title = DataBundle.message("transfer.tasks.title")
      setOKButtonText(DataBundle.message("transfer.tasks.run"))
      reload()
      init()
    }

    private fun reload() {
      model.clear()
      TransferTasks.getInstance().all.forEach(model::addElement)
      if (!model.isEmpty) list.selectedIndex = 0
    }

    override fun createCenterPanel(): JComponent = JBScrollPane(list).apply { preferredSize = JBUI.size(560, 260) }

    override fun createLeftSideActions(): Array<Action> = arrayOf(object : AbstractAction(DataBundle.message("transfer.tasks.delete")) {
      override fun actionPerformed(e: ActionEvent?) {
        val task = list.selectedValue ?: return
        TransferTasks.getInstance().remove(task.name)
        reload()
      }
    })

    override fun doValidate() = if (list.selectedValue == null) com.intellij.openapi.ui.ValidationInfo(DataBundle.message("transfer.tasks.none"), list) else null

    override fun doOKAction() {
      val task = list.selectedValue ?: return
      super.doOKAction()
      val connections = DataConnections.getInstance()
      if (connections.find(task.spec.sourceId) == null || connections.find(task.spec.targetId) == null) {
        Messages.showErrorDialog(explorer.project, DataBundle.message("transfer.tasks.missing", task.name), DataBundle.message("transfer.tasks.title"))
        return
      }
      start(explorer.project, task.spec, explorer)
    }

    private fun describe(task: SavedTransfer): String {
      val connections = DataConnections.getInstance()
      val from = connections.find(task.spec.sourceId)?.name ?: "?"
      val to = connections.find(task.spec.targetId)?.name ?: "?"
      val what = task.spec.objects.ifEmpty { listOfNotNull(task.spec.pattern.ifEmpty { null }) }.joinToString().ifEmpty { DataBundle.message("transfer.source.all") }
      return DataBundle.message("transfer.tasks.item", task.name, from, to, what)
    }
  }

  /**
   * Runs [spec] in the background with a progress bar and a cancel button. The write rules of the target apply first.
   * Each side gets a session of its own, so the tree stays free while the transfer runs.
   */
  fun start(project: Project, spec: TransferSpec, explorer: DataExplorer?) {
    val connections = DataConnections.getInstance()
    val sourceConfig = connections.find(spec.sourceId) ?: return
    val targetConfig = connections.find(spec.targetId) ?: return
    if (!ConnectionDecor.allowWrite(project, targetConfig.id)) return
    if (spec.move && !ConnectionDecor.allowWrite(project, sourceConfig.id)) return
    val title = DataBundle.message("transfer.progress.title", sourceConfig.name, targetConfig.name)
    background(project, title, { explorer?.refreshConnection(targetConfig.id) }) { monitor ->
      TransferDialog.open(sourceConfig).use { source ->
        TransferDialog.open(targetConfig).use { target -> Transfers.run(spec, source, target, targetConfig, monitor, sourceConfig) }
      }
    }
  }

  /** Runs [work] as a background task, then shows its summary. [done] runs on the EDT after the work. */
  private fun background(project: Project, title: String, done: (() -> Unit)?, work: (TransferMonitor) -> TransferSummary) {
    object : Task.Backgroundable(project, title, true) {
      private var summary: TransferSummary? = null

      override fun run(indicator: ProgressIndicator) {
        indicator.isIndeterminate = false
        summary = work(IndicatorMonitor(indicator))
      }

      override fun onSuccess() {
        done?.invoke()
        summary?.let { show(project, title, it) }
      }

      override fun onThrowable(error: Throwable) {
        done?.invoke()
        Messages.showErrorDialog(project, error.message ?: error.javaClass.simpleName, title)
      }
    }.queue()
  }

  internal class IndicatorMonitor(private val indicator: ProgressIndicator) : TransferMonitor {
    private var index = 0
    private var count = 1

    override fun item(name: String, index: Int, count: Int) {
      this.index = index
      this.count = count.coerceAtLeast(1)
      indicator.text = DataBundle.message("transfer.progress.item", name, index + 1, count)
      indicator.text2 = ""
      indicator.fraction = index.toDouble() / this.count
    }

    override fun rows(done: Long, total: Long) {
      indicator.text2 = if (total > 0) DataBundle.message("transfer.progress.rows.of", done, total) else DataBundle.message("transfer.progress.rows", done)
      val part = if (total > 0) (done.toDouble() / total).coerceIn(0.0, 1.0) else 0.0
      indicator.fraction = (index + part) / count
    }

    override val cancelled: Boolean get() = indicator.isCanceled
  }

  /** Shows the result of each item of [summary]. */
  fun show(project: Project, title: String, summary: TransferSummary) {
    Messages.showMessageDialog(project, summaryText(summary), title,
                               if (summary.failed.isEmpty() && !summary.cancelled) Messages.getInformationIcon() else Messages.getWarningIcon())
  }

  fun summaryText(summary: TransferSummary): String = buildString {
    append(DataBundle.message(if (summary.cancelled) "transfer.summary.cancelled" else "transfer.summary", summary.items.size, summary.rows, summary.failed.size))
    for (item in summary.items.take(MAX_ITEMS)) {
      append('\n')
      append(item.error?.let { DataBundle.message("transfer.summary.error", item.name, item.rows, it.take(MAX_ERROR)) }
             ?: DataBundle.message("transfer.summary.item", item.name, item.rows))
      if (item.skipped > 0) append(' ').append(DataBundle.message("transfer.summary.skipped", item.skipped))
    }
    if (summary.items.size > MAX_ITEMS) append('\n').append(DataBundle.message("transfer.summary.more", summary.items.size - MAX_ITEMS))
    summary.warnings.distinct().take(MAX_ITEMS).forEach { append("\n").append(it) }
  }

  private const val MAX_ITEMS = 25
  private const val MAX_ERROR = 300
}
