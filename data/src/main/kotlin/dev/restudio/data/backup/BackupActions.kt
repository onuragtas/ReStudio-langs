package dev.restudio.data.backup

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.DataConnector
import dev.restudio.data.model.DataPasswords
import dev.restudio.data.mongo.MongoSession
import dev.restudio.data.redis.RedisSession
import dev.restudio.data.transfer.TransferActions
import dev.restudio.data.transfer.TransferDialog
import dev.restudio.data.transfer.TransferSource
import dev.restudio.data.transfer.Transfers
import dev.restudio.data.ui.ConnectionDecor
import dev.restudio.data.ui.DataExplorer
import java.nio.file.Files

/** The backup actions of the "Databases" tree: back up, restore, and the backup history of a connection. */
object BackupActions {
  fun create(explorer: DataExplorer): List<AnAction> = listOf(BackupAction(explorer), RestoreAction(explorer), HistoryAction(explorer))

  /**
   * What a backup of the tree selection contains: the source of a transfer (a schema, a database, tables, collections
   * or keys), or the whole connection when the selection is the connection.
   */
  internal fun scope(explorer: DataExplorer): TransferSource? {
    val (config, node, _) = explorer.selection() ?: return null
    if (!Backups.supported(config.kind)) return null
    TransferActions.source(explorer)?.let { return it }
    return when {
      node == null -> TransferSource(config, emptyMap(), emptyList())
      node.kind == NodeKind.DATABASE && Transfers.family(config.kind) == Transfers.Family.SQL ->
        TransferSource(config, node.path.filterKeys { it == JdbcSession.CATALOG }, emptyList())
      else -> null
    }
  }

  /** The target of a restore: the schema or the database of the selection, or the connection. Null when a restore cannot go there. */
  internal fun target(config: ConnectionConfig, node: DataNode?): Map<String, String>? {
    if (!Backups.supported(config.kind)) return null
    if (node != null && node.kind != NodeKind.DATABASE && node.kind != NodeKind.SCHEMA) return null
    val path = node?.path.orEmpty()
    return when (config.kind) {
      DataKind.SQLITE -> emptyMap()
      DataKind.MYSQL -> path.filterKeys { it == JdbcSession.CATALOG }
      DataKind.REDIS -> path.filterKeys { it == RedisSession.DB }.takeIf { path[RedisSession.DEFAULT] == null }.orEmpty()
      DataKind.MONGODB -> path.filterKeys { it == MongoSession.DATABASE }
      else -> path.filterKeys { it == JdbcSession.CATALOG || it == JdbcSession.SCHEMA }
    }
  }

  private abstract class TreeAction(protected val explorer: DataExplorer, key: String, icon: javax.swing.Icon) :
    DumbAwareAction(DataBundle.message(key), null, icon) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private class BackupAction(explorer: DataExplorer) : TreeAction(explorer, "backup.action", AllIcons.Actions.MenuSaveall) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabledAndVisible = scope(explorer) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
      val source = scope(explorer) ?: return
      val dialog = BackupDialog(explorer.project, source.config, source.path, source.objects, source.pattern)
      if (!dialog.showAndGet()) return
      backup(explorer.project, dialog.request())
    }
  }

  private class RestoreAction(explorer: DataExplorer) : TreeAction(explorer, "restore.action", AllIcons.Actions.Rollback) {
    override fun update(e: AnActionEvent) {
      val selection = explorer.selection()
      e.presentation.isEnabledAndVisible = selection != null && target(selection.first, selection.second) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
      val (config, node, _) = explorer.selection() ?: return
      val path = target(config, node) ?: return
      restore(explorer, config, path, "")
    }
  }

  private class HistoryAction(explorer: DataExplorer) : TreeAction(explorer, "backup.history.action", AllIcons.Vcs.History) {
    override fun update(e: AnActionEvent) {
      val selection = explorer.selection()
      e.presentation.isEnabledAndVisible = selection != null && Backups.supported(selection.first.kind)
    }

    override fun actionPerformed(e: AnActionEvent) {
      val config = explorer.selection()?.first ?: return
      val dialog = BackupHistoryDialog(explorer.project, config)
      if (!dialog.showAndGet()) return
      val entry = dialog.selected ?: return
      restore(explorer, config, entry.path, entry.file)
    }
  }

  /** Opens the restore dialog, asks the write rules of the connection, then runs the restore in the background. */
  private fun restore(explorer: DataExplorer, config: ConnectionConfig, path: Map<String, String>, file: String) {
    val project = explorer.project
    val dialog = RestoreDialog(project, config, path, file)
    if (!dialog.showAndGet()) return
    if (!ConnectionDecor.allowWrite(project, config.id)) return
    val request = dialog.request()
    val title = DataBundle.message("restore.progress", config.name)
    run(project, title, { explorer.refreshConnection(config.id) }) { monitor ->
      TransferDialog.open(config).use { session ->
        val (own, password) = DataConnector.credentials(config, DataPasswords.get(config.id))
        Backups.restore(request.copy(config = own), session, password, monitor)
      }
    }
  }

  /** Runs [request] in the background, then adds it to the history. */
  fun backup(project: Project, request: BackupRequest) {
    BackupFileNames.remember(request.file)
    val title = DataBundle.message("backup.progress", request.config.name)
    run(project, title, null) { monitor ->
      val result = TransferDialog.open(request.config).use { session ->
        val (own, password) = DataConnector.credentials(request.config, DataPasswords.get(request.config.id))
        Backups.backup(request.copy(config = own), session, password, monitor)
      }
      if (result.ok && Files.isRegularFile(request.file)) {
        val scope = (request.path.values.toList() + request.objects.take(MAX_SCOPE) + listOfNotNull(request.pattern.ifEmpty { null })).joinToString("/")
        BackupHistory.getInstance().add(BackupEntry(request.config.id, request.file.toString(), System.currentTimeMillis(), Files.size(request.file),
                                                    result.method, request.path, scope))
      }
      result
    }
  }

  /** Runs [work] as a background task with a cancel button, then shows the result and the log. */
  private fun run(project: Project, title: String, done: (() -> Unit)?, work: (BackupMonitor) -> BackupResult) {
    object : Task.Backgroundable(project, title, true) {
      private var result: BackupResult? = null

      override fun run(indicator: ProgressIndicator) {
        indicator.isIndeterminate = true
        result = work(TaskMonitor(indicator))
      }

      override fun onSuccess() {
        done?.invoke()
        val result = result ?: return
        val header = DataBundle.message(
          when {
            result.cancelled -> "backup.result.cancelled"
            result.ok -> "backup.result.ok"
            else -> "backup.result.failed"
          }, result.method)
        BackupLogDialog(project, title, header, result.log).show()
      }

      override fun onThrowable(error: Throwable) {
        done?.invoke()
        Messages.showErrorDialog(project, error.message ?: error.javaClass.simpleName, title)
      }
    }.queue()
  }

  /** Shows the progress of the built-in method, and the last line of the log of a native tool. */
  private class TaskMonitor(private val indicator: ProgressIndicator) : BackupMonitor {
    private val rows = TransferActions.IndicatorMonitor(indicator)

    override fun item(name: String, index: Int, count: Int) {
      if (count > 1) indicator.isIndeterminate = false
      rows.item(name, index, count)
    }

    override fun rows(done: Long, total: Long) {
      if (total > 0) indicator.isIndeterminate = false
      rows.rows(done, total)
    }

    override val cancelled: Boolean get() = indicator.isCanceled

    override fun log(line: String) {
      indicator.text2 = line.take(MAX_LINE)
    }
  }

  private const val MAX_SCOPE = 3
  private const val MAX_LINE = 200
}
