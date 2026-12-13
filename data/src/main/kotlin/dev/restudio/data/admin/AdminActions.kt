package dev.restudio.data.admin

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import dev.restudio.data.DataBundle
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.schema.sqlDialect
import dev.restudio.data.ui.DataExplorer
import javax.swing.Icon

/** The server actions of the "Databases" tree for a SQL connection: the server tab and the value search. */
object AdminActions {
  fun create(explorer: DataExplorer): List<AnAction> = listOf(ServerAction(explorer), SearchValueAction(explorer))

  private abstract class AdminAction(protected val explorer: DataExplorer, key: String, icon: Icon) : DumbAwareAction(DataBundle.message(key), null, icon) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
      e.presentation.isEnabledAndVisible = explorer.selection()?.first?.sqlDialect?.let(::accepts) == true
    }

    abstract fun accepts(dialect: JdbcDialect): Boolean
  }

  private class ServerAction(explorer: DataExplorer) : AdminAction(explorer, "admin.action", AllIcons.Nodes.DataSchema) {
    override fun accepts(dialect: JdbcDialect) = AdminSql.hasSessions(dialect)

    override fun actionPerformed(e: AnActionEvent) {
      val config = explorer.selection()?.first ?: return
      DatabaseServerFile.open(explorer.project, config.id, config.name)
    }
  }

  private class SearchValueAction(explorer: DataExplorer) : AdminAction(explorer, "admin.search.action", AllIcons.Actions.Find) {
    override fun accepts(dialect: JdbcDialect) = true

    override fun actionPerformed(e: AnActionEvent) {
      val (config, node, _) = explorer.selection() ?: return
      ValueSearchDialog.show(explorer.project, config.id, config.name, schemaOf(config, node?.path.orEmpty()))
    }

    /** The schema of the selected node: the schema of PostgreSQL, Oracle and SQL Server, the database of MySQL. */
    private fun schemaOf(config: ConnectionConfig, path: Map<String, String>): String? =
      if (config.sqlDialect == JdbcDialect.MYSQL) path[JdbcSession.CATALOG] else path[JdbcSession.SCHEMA]
  }
}
