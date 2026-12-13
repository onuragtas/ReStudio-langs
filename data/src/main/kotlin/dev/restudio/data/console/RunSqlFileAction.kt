package dev.restudio.data.console

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.VirtualFile
import dev.restudio.data.DataBundle
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.DataSessions
import dev.restudio.data.ui.DataConsoleEditor
import dev.restudio.data.ui.DataConsoleFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runs a `.sql` file of the project on a SQL connection. The user picks the connection. The statements run as a script
 * in the console of the connection, and the results show there.
 */
class RunSqlFileAction : DumbAwareAction() {
  override fun update(e: AnActionEvent) {
    val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
    e.presentation.isEnabledAndVisible = e.project != null && file != null && isSqlFile(file)
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
    val connections = DataConnections.getInstance().all.filter { it.kind in SQL_KINDS }
    if (connections.isEmpty()) {
      Messages.showInfoMessage(project, DataBundle.message("run.file.no.connection"), DataBundle.message("run.file.title"))
      return
    }
    JBPopupFactory.getInstance().createPopupChooserBuilder(connections)
      .setTitle(DataBundle.message("run.file.choose"))
      .setRenderer(object : com.intellij.ui.SimpleListCellRenderer<ConnectionConfig>() {
        override fun customize(list: javax.swing.JList<out ConnectionConfig>, value: ConnectionConfig?, index: Int, selected: Boolean, hasFocus: Boolean) {
          text = value?.let { "${it.name}  ${it.location()}" }
        }
      })
      .setItemChosenCallback { run(project, file, it) }
      .createPopup()
      .showInBestPositionFor(e.dataContext)
  }

  override fun getActionUpdateThread() = ActionUpdateThread.BGT

  companion object {
    private val SQL_KINDS = setOf(DataKind.POSTGRESQL, DataKind.MYSQL, DataKind.SQLITE, DataKind.ORACLE, DataKind.SQLSERVER)

    fun isSqlFile(file: VirtualFile): Boolean = !file.isDirectory && file !is DataConsoleFile && file.extension.equals("sql", ignoreCase = true)

    /** Runs the text of [file] as a script on [config]. The open document gives the text, so a change that is not saved counts. */
    fun run(project: Project, file: VirtualFile, config: ConnectionConfig) {
      val text = FileDocumentManager.getInstance().getDocument(file)?.text ?: String(file.contentsToByteArray(), file.charset)
      val folder = runCatching { file.parent?.toNioPath() }.getOrNull()
      val sessions = DataSessions.getInstance(project)
      sessions.scope.launch {
        withContext(Dispatchers.EDT) {
          DataConsoleEditor.open(project, config.id, config.name, "sql", null)?.runScript(text, folder)
        }
      }
    }
  }
}
