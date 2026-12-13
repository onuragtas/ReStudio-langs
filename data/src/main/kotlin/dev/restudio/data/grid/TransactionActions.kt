package dev.restudio.data.grid

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectCloseHandler
import com.intellij.openapi.ui.Messages
import dev.restudio.data.DataBundle
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataSessions
import dev.restudio.data.model.Transactions
import dev.restudio.data.ui.DataConsoleFile
import dev.restudio.data.ui.TableDataFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * The transaction actions of the console and the data editor: the commit mode, Commit and Rollback. Also the
 * questions about pending changes before a disconnect, before the last editor of a connection closes, and before the
 * project closes.
 */
object TransactionActions {
  fun create(project: Project, connectionId: String, after: () -> Unit = {}): List<AnAction> = listOf(
    ModeAction(project, connectionId),
    FinishAction(project, connectionId, Transactions.Finish.COMMIT, after),
    FinishAction(project, connectionId, Transactions.Finish.ROLLBACK, after),
  )

  /**
   * Asks what to do with the pending changes of the connection. Gives null when the user cancels, and also when
   * nothing is pending. A [cancellable] question has a Cancel button.
   */
  fun ask(project: Project, connectionId: String, cancellable: Boolean): Transactions.Finish? {
    if (!Transactions.getInstance(project).isPending(connectionId)) return null
    val name = DataConnections.getInstance().find(connectionId)?.name ?: connectionId
    val message = DataBundle.message("tx.pending.message", name)
    val title = DataBundle.message("tx.pending.title")
    val commit = DataBundle.message("tx.commit")
    val rollback = DataBundle.message("tx.rollback")
    val buttons = if (cancellable) arrayOf(commit, rollback, Messages.getCancelButton()) else arrayOf(commit, rollback)
    return when (Messages.showDialog(project, message, title, buttons, 0, Messages.getWarningIcon())) {
      0 -> Transactions.Finish.COMMIT
      1 -> Transactions.Finish.ROLLBACK
      else -> null
    }
  }

  /** Runs [then] when nothing is pending, or after the Commit or Rollback that the user chose. Cancel does not run it. */
  fun resolveBeforeDisconnect(project: Project, connectionId: String, then: () -> Unit) {
    val transactions = Transactions.getInstance(project)
    if (!transactions.isPending(connectionId)) return then()
    val finish = ask(project, connectionId, cancellable = true) ?: return
    DataSessions.getInstance(project).scope.launch {
      runCatching { transactions.finish(connectionId, finish) }
      withContext(Dispatchers.EDT) { then() }
    }
  }

  /**
   * An editor of [connectionId] closed. When no other console or data editor of the connection stays open and changes
   * are pending, the user commits or rolls back.
   */
  fun editorClosed(project: Project, connectionId: String) {
    if (project.isDisposed || !Transactions.getInstance(project).isPending(connectionId)) return
    ApplicationManager.getApplication().invokeLater({
      val open = FileEditorManager.getInstance(project).openFiles.any {
        (it as? DataConsoleFile)?.connectionId == connectionId || (it as? TableDataFile)?.connectionId == connectionId
      }
      if (open) return@invokeLater
      val finish = ask(project, connectionId, cancellable = false) ?: return@invokeLater
      DataSessions.getInstance(project).scope.launch { runCatching { Transactions.getInstance(project).finish(connectionId, finish) } }
    }, project.disposed)
  }

  private class ModeAction(private val project: Project, private val connectionId: String) :
    ToggleAction(DataBundle.message("tx.manual"), DataBundle.message("tx.manual.description"), null), DumbAware {
    init {
      templatePresentation.putClientProperty(ActionUtil.SHOW_TEXT_IN_TOOLBAR, true)
    }

    override fun update(e: AnActionEvent) {
      super.update(e)
      val transactions = Transactions.getInstance(project)
      e.presentation.text = when {
        transactions.isPending(connectionId) -> DataBundle.message("tx.mode.pending")
        transactions.isManual(connectionId) -> DataBundle.message("tx.mode.manual")
        else -> DataBundle.message("tx.mode.auto")
      }
    }

    override fun isSelected(e: AnActionEvent) = Transactions.getInstance(project).isManual(connectionId)

    override fun setSelected(e: AnActionEvent, state: Boolean) {
      val transactions = Transactions.getInstance(project)
      // The drivers commit the open transaction when the auto-commit turns on, so the user decides first.
      val finish = if (!state && transactions.isPending(connectionId)) ask(project, connectionId, cancellable = true) ?: return else null
      DataSessions.getInstance(project).scope.launch {
        val result = runCatching {
          if (finish != null) transactions.finish(connectionId, finish)
          transactions.setManual(connectionId, state)
        }
        withContext(Dispatchers.EDT) {
          val error = result.exceptionOrNull()
          if (error != null) Messages.showErrorDialog(project, error.message ?: error.javaClass.simpleName, DataBundle.message("tx.manual"))
          else if (result.getOrNull() == false) Messages.showInfoMessage(project, DataBundle.message("tx.unsupported"), DataBundle.message("tx.manual"))
        }
      }
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private class FinishAction(
    private val project: Project,
    private val connectionId: String,
    private val finish: Transactions.Finish,
    private val after: () -> Unit,
  ) : DumbAwareAction(
    DataBundle.message(if (finish == Transactions.Finish.COMMIT) "tx.commit" else "tx.rollback"), null,
    if (finish == Transactions.Finish.COMMIT) AllIcons.Actions.Commit else AllIcons.Actions.Rollback,
  ) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = Transactions.getInstance(project).isManual(connectionId)
    }

    override fun actionPerformed(e: AnActionEvent) {
      DataSessions.getInstance(project).scope.launch {
        val result = runCatching { Transactions.getInstance(project).finish(connectionId, finish) }
        withContext(Dispatchers.EDT) {
          result.exceptionOrNull()?.let { Messages.showErrorDialog(project, it.message ?: it.javaClass.simpleName, e.presentation.text) }
          after()
        }
      }
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }
}

/** Asks about the pending changes of each connection before the project closes. Cancel keeps the project open. */
class PendingTransactionsCloseHandler : ProjectCloseHandler {
  override fun canClose(project: Project): Boolean {
    val transactions = Transactions.getInstance(project)
    for (id in transactions.pendingIds()) {
      val finish = TransactionActions.ask(project, id, cancellable = true) ?: return false
      ProgressManager.getInstance().runProcessWithProgressSynchronously(
        { runBlocking { runCatching { transactions.finish(id, finish) } } },
        DataBundle.message("tx.pending.title"), false, project,
      )
    }
    return true
  }
}
