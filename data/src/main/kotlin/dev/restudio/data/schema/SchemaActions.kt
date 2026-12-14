package dev.restudio.data.schema

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.testFramework.LightVirtualFile
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataSessions
import dev.restudio.data.ui.ConnectionDecor
import dev.restudio.data.ui.DataConsoleEditor
import dev.restudio.data.ui.DataExplorer
import dev.restudio.data.ui.TreeBulk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.swing.Icon
import javax.swing.tree.DefaultMutableTreeNode

/** The SQL dialect of a connection, or null for a source without SQL. */
val ConnectionConfig.sqlDialect: JdbcDialect? get() = JdbcDialect.entries.firstOrNull { it.name == kind.name }

/** The JDBC session of a session, or an error for a source without SQL. */
internal fun DataSession.requireJdbc(): JdbcSession = jdbc() ?: error(DataBundle.message("schema.error.sql"))

/**
 * The schema actions of the "Databases" tree: show the DDL, create, change, drop and truncate a table, edit a comment,
 * the ER diagram, the schema comparison, the PostgreSQL extensions and partitions.
 */
object SchemaActions {
  fun create(explorer: DataExplorer): List<AnAction> = listOf(
    ShowDdlAction(explorer), NewTableAction(explorer), ModifyTableAction(explorer), CommentAction(explorer), TruncateAction(explorer),
    DropAction(explorer), NewPartitionAction(explorer), InstallExtensionAction(explorer), DiagramAction(explorer), CompareAction(explorer),
  )

  /** The selection of the tree, when it is below a SQL connection. */
  internal class Context(val explorer: DataExplorer, val config: ConnectionConfig, val node: DataNode?, val row: DefaultMutableTreeNode) {
    val dialect: JdbcDialect = config.sqlDialect!!
    val project: Project get() = explorer.project

    /**
     * The path of the schema or the database of the selection, or null when the selection is above a schema. SQLite
     * has one schema, so its path is empty.
     */
    val schemaPath: Map<String, String>?
      get() {
        if (dialect == JdbcDialect.SQLITE) return emptyMap()
        val path = node?.path ?: return null
        val keys = if (dialect == JdbcDialect.MYSQL) listOf(JdbcSession.CATALOG) else listOf(JdbcSession.CATALOG, JdbcSession.SCHEMA)
        val result = path.filterKeys { it in keys }
        val needed = if (dialect == JdbcDialect.MYSQL) JdbcSession.CATALOG else JdbcSession.SCHEMA
        return result.takeIf { needed in it }
      }

    /** The name of the schema or the database of the selection, for the titles. */
    val schemaName: String
      get() = schemaPath?.let { it[JdbcSession.SCHEMA] ?: it[JdbcSession.CATALOG] } ?: config.name
  }

  internal fun context(explorer: DataExplorer): Context? {
    val (config, node, row) = explorer.selection() ?: return null
    if (config.sqlDialect == null) return null
    return Context(explorer, config, node, row)
  }

  private abstract class SchemaAction(
    protected val explorer: DataExplorer,
    text: String,
    icon: Icon?,
    private val writes: Boolean = false,
    /** True for an action that works on all the selected rows. The other actions show only for one row. */
    private val bulk: Boolean = false,
  ) : DumbAwareAction(text, null, icon) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
      val context = context(explorer)
      e.presentation.isVisible = context != null && (bulk || explorer.tree.selectionCount == 1) && visible(context)
      e.presentation.isEnabled = e.presentation.isVisible && !(writes && context!!.config.readOnly)
    }

    override fun actionPerformed(e: AnActionEvent) {
      val context = context(explorer) ?: return
      if (visible(context)) perform(context)
    }

    abstract fun visible(context: Context): Boolean
    abstract fun perform(context: Context)
  }

  private class ShowDdlAction(explorer: DataExplorer) : SchemaAction(explorer, DataBundle.message("schema.ddl.show"), AllIcons.Actions.Preview) {
    override fun visible(context: Context): Boolean {
      val node = context.node ?: return false
      return node.kind == NodeKind.TABLE || node.kind == NodeKind.VIEW || node.path.containsKey(SchemaObjects.OBJECT_TYPE) && node.kind == NodeKind.OTHER
    }

    override fun perform(context: Context) {
      val node = context.node ?: return
      background(context, DataBundle.message("schema.ddl.title"), { SchemaDdl(it.requireJdbc()).ddl(node) }) { text ->
        val file = LightVirtualFile(node.name + ".sql", text)
        OpenFileDescriptor(context.project, file).navigate(true)
      }
    }
  }

  private class NewTableAction(explorer: DataExplorer) : SchemaAction(explorer, DataBundle.message("schema.table.new"), AllIcons.General.Add, writes = true) {
    override fun visible(context: Context) = context.schemaPath != null && context.node?.kind != NodeKind.OTHER

    override fun perform(context: Context) {
      val path = context.schemaPath ?: return
      background(context, DataBundle.message("schema.table.new"), { SchemaReader(it.requireJdbc()).qualifier(path) }) { schema ->
        val dialog = TableDesignerDialog(context.project, context.dialect, null, schema)
        if (dialog.showAndGet()) run(context, dialog.script().statements, folderRow(context.row))
      }
    }
  }

  private class ModifyTableAction(explorer: DataExplorer) : SchemaAction(explorer, DataBundle.message("schema.table.modify"), AllIcons.Actions.Edit, writes = true) {
    override fun visible(context: Context) = context.node?.kind == NodeKind.TABLE

    override fun perform(context: Context) {
      val node = context.node ?: return
      background(context, DataBundle.message("schema.table.modify"), { SchemaReader(it.requireJdbc()).table(node.path) }) { table ->
        val dialog = TableDesignerDialog(context.project, context.dialect, table, table.schema)
        if (dialog.showAndGet()) run(context, dialog.script().statements, folderRow(context.row))
      }
    }
  }

  /** Edits the comment of a table or a column. */
  private class CommentAction(explorer: DataExplorer) : SchemaAction(explorer, DataBundle.message("schema.comment.edit"), AllIcons.General.Balloon, writes = true) {
    override fun visible(context: Context): Boolean {
      val node = context.node ?: return false
      val commented = context.dialect == JdbcDialect.POSTGRESQL || context.dialect == JdbcDialect.MYSQL || context.dialect == JdbcDialect.ORACLE
      return commented && (node.kind == NodeKind.TABLE || (node.kind == NodeKind.COLUMN || node.kind == NodeKind.KEY) && node.path.containsKey(JdbcSession.TABLE))
    }

    override fun perform(context: Context) {
      val node = context.node ?: return
      val column = node.name.takeIf { node.kind != NodeKind.TABLE }
      background(context, DataBundle.message("schema.comment.edit"), { SchemaReader(it.requireJdbc()).table(node.path) }) { table ->
        val old = if (column == null) table.comment else table.column(column)?.comment
        val text = Messages.showMultilineInputDialog(context.project, DataBundle.message("schema.comment.prompt", column ?: table.name),
                                                     DataBundle.message("schema.comment.edit"), old.orEmpty(), null, null) ?: return@background
        val changed = if (column == null) table.copy(comment = text.trim())
                      else table.copy(columns = table.columns.map { if (it.name == column) it.copy(comment = text.trim()) else it })
        val script = DdlGenerator(context.dialect).alter(table, changed)
        if (script.statements.isEmpty()) return@background
        // The parent row shows the comment: the tables folder of a table, the table of a column.
        run(context, script.statements, context.row.parent as? DefaultMutableTreeNode ?: context.row)
      }
    }
  }

  private class TruncateAction(explorer: DataExplorer) : SchemaAction(explorer, DataBundle.message("schema.table.truncate"), AllIcons.Actions.GC, writes = true, bulk = true) {
    override fun visible(context: Context) = explorer.selectedObjects { _, node -> node.kind == NodeKind.TABLE } != null

    override fun perform(context: Context) {
      val nodes = nodes(explorer.selectedObjects { _, node -> node.kind == NodeKind.TABLE }?.second ?: return)
      background(context, DataBundle.message("schema.table.truncate"), { session ->
        val reader = SchemaReader(session.requireJdbc())
        DdlGenerator(context.dialect).truncate(nodes.map { reader.qualifier(it.path) to it.path.getValue(JdbcSession.TABLE) })
      }) { statements ->
        val sql = TreeBulk.list(statements)
        val question = nodes.singleOrNull()?.let { DataBundle.message("schema.truncate.confirm", it.name, sql) }
                       ?: DataBundle.message("schema.truncate.confirm.many", nodes.size, TreeBulk.list(nodes.map { it.name }))
        if (confirm(context, question, DataBundle.message("schema.table.truncate"))) runEach(context, statements, emptyList())
      }
    }
  }

  private class DropAction(explorer: DataExplorer) : SchemaAction(explorer, DataBundle.message("schema.drop"), AllIcons.General.Remove, writes = true, bulk = true) {
    private fun accepts(node: DataNode): Boolean =
      node.kind == NodeKind.TABLE || node.kind == NodeKind.VIEW || node.kind == NodeKind.OTHER && node.path.containsKey(SchemaObjects.OBJECT_TYPE)

    override fun visible(context: Context): Boolean = explorer.selectedObjects { _, node -> accepts(node) } != null

    override fun perform(context: Context) {
      val rows = explorer.selectedObjects { _, node -> accepts(node) }?.second ?: return
      val nodes = nodes(rows)
      background(context, DataBundle.message("schema.drop"), { session ->
        val ddl = SchemaDdl(session.requireJdbc())
        nodes.map { it to ddl.dropSql(it) }
      }) { found ->
        val fixed = found.filter { it.second == null }.map { it.first.name }
        if (fixed.isNotEmpty()) {
          Messages.showInfoMessage(context.project, DataBundle.message("schema.drop.none", TreeBulk.list(fixed)), DataBundle.message("schema.drop"))
          return@background
        }
        // The tables go last, because the other objects can be parts of them.
        val statements = found.sortedBy { (node, _) -> listOf(NodeKind.OTHER, NodeKind.VIEW, NodeKind.TABLE).indexOf(node.kind) }.map { it.second!! }
        val question = nodes.singleOrNull()?.let { DataBundle.message("schema.drop.confirm", it.name, statements.single()) }
                       ?: DataBundle.message("schema.drop.confirm.many", nodes.size, TreeBulk.list(statements))
        if (confirm(context, question, DataBundle.message("schema.drop"))) runEach(context, statements, rows)
      }
    }
  }

  /** Opens a console with a CREATE TABLE … PARTITION OF statement for the partitioned PostgreSQL table. */
  private class NewPartitionAction(explorer: DataExplorer) : SchemaAction(explorer, DataBundle.message("schema.partition.new"), AllIcons.General.Add, writes = true) {
    override fun visible(context: Context): Boolean =
      context.dialect == JdbcDialect.POSTGRESQL && context.node?.path?.get(JdbcSession.TYPE) == SchemaObjects.PARTITION && context.node.kind == NodeKind.FOLDER

    override fun perform(context: Context) {
      val node = context.node ?: return
      val table = node.path.getValue(JdbcSession.TABLE)
      val schema = node.path[JdbcSession.SCHEMA]
      background(context, DataBundle.message("schema.partition.new"), { session ->
        SchemaObjects.rows(session.requireJdbc(), "SELECT pg_get_partkeydef(c.oid) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace " +
                                                  "WHERE n.nspname = ? AND c.relname = ?", listOf(schema, table)).firstOrNull()?.firstOrNull().orEmpty()
      }) { key ->
        val text = partitionTemplate(DdlGenerator(JdbcDialect.POSTGRESQL), schema, table, key)
        val file = DataConsoleEditor.openNew(context.project, context.config.id, context.config.name, "sql")
        DataConsoleEditor.appendText(context.project, file, text)
      }
    }
  }

  /** Installs a PostgreSQL extension that the server has and the database does not have. */
  private class InstallExtensionAction(explorer: DataExplorer) : SchemaAction(explorer, DataBundle.message("schema.extension.install"), AllIcons.General.Add, writes = true) {
    override fun visible(context: Context): Boolean =
      context.dialect == JdbcDialect.POSTGRESQL && context.node?.path?.get(JdbcSession.TYPE) == SchemaObjects.EXTENSION && context.node.kind == NodeKind.FOLDER

    override fun perform(context: Context) {
      background(context, DataBundle.message("schema.extension.install"), { session ->
        SchemaObjects.rows(session.requireJdbc(), "SELECT name FROM pg_available_extensions WHERE installed_version IS NULL ORDER BY name").map { it[0].orEmpty() }
      }) { names ->
        if (names.isEmpty()) {
          Messages.showInfoMessage(context.project, DataBundle.message("schema.extension.none"), DataBundle.message("schema.extension.install"))
          return@background
        }
        val name = Messages.showEditableChooseDialog(DataBundle.message("schema.extension.prompt"), DataBundle.message("schema.extension.install"), null,
                                                     names.toTypedArray(), names.first(), null)?.trim()?.takeIf { it.isNotEmpty() } ?: return@background
        run(context, listOf("CREATE EXTENSION IF NOT EXISTS ${DdlGenerator(JdbcDialect.POSTGRESQL).quote(name)}"), context.row)
      }
    }
  }

  private class DiagramAction(explorer: DataExplorer) : SchemaAction(explorer, DataBundle.message("schema.diagram"), AllIcons.FileTypes.Diagram) {
    override fun visible(context: Context) = context.schemaPath != null && context.node?.kind.let { it == null || it == NodeKind.SCHEMA || it == NodeKind.DATABASE || it == NodeKind.FOLDER }

    override fun perform(context: Context) {
      val path = context.schemaPath ?: return
      ErDiagramFile.open(context.project, context.config.id, context.config.name, context.schemaName, path)
    }
  }

  private class CompareAction(explorer: DataExplorer) : SchemaAction(explorer, DataBundle.message("schema.compare"), AllIcons.Actions.Diff) {
    override fun visible(context: Context) = context.schemaPath != null && context.node?.kind.let { it == null || it == NodeKind.SCHEMA || it == NodeKind.DATABASE }

    override fun perform(context: Context) {
      SchemaCompareDialog(context.project, context.config, context.schemaPath ?: return).show()
    }
  }

  /** The statement that makes a new partition of [table], with the bounds of its partition [key] to fill in. */
  fun partitionTemplate(generator: DdlGenerator, schema: String?, table: String, key: String): String {
    val bounds = when {
      key.startsWith("LIST", ignoreCase = true) -> "FOR VALUES IN ( /* values */ )"
      key.startsWith("HASH", ignoreCase = true) -> "FOR VALUES WITH (MODULUS 4, REMAINDER 0)"
      else -> "FOR VALUES FROM ( /* from */ ) TO ( /* to */ )"
    }
    return "-- ${DataBundle.message("schema.partition.key", key)}\n" +
           "CREATE TABLE ${generator.qualified(schema, table + "_part")} PARTITION OF ${generator.qualified(schema, table)} $bounds;"
  }

  /** The tables folder of a table row, or the row itself. A new table shows in it after the refresh. */
  private fun folderRow(row: DefaultMutableTreeNode): DefaultMutableTreeNode {
    val node = (row.userObject as? dev.restudio.data.ui.NodeItem)?.node
    return if (node?.kind == NodeKind.TABLE) row.parent as? DefaultMutableTreeNode ?: row else row
  }

  private fun nodes(rows: List<DefaultMutableTreeNode>): List<DataNode> = rows.mapNotNull { (it.userObject as? dev.restudio.data.ui.NodeItem)?.node }

  /** Runs each of [statements], also after an error, and shows the errors at the end. The user agreed to them already. The tree then reads the rows around [rows] again. */
  private fun runEach(context: Context, statements: List<String>, rows: List<DefaultMutableTreeNode>) {
    if (!ConnectionDecor.allowWrite(context.project, context.config.id, confirmed = true)) return
    background(context, DataBundle.message("schema.error.title"), { session -> TreeBulk.run(statements) { session.execute(it) } }) { result ->
      context.explorer.refreshAround(rows)
      TreeBulk.showErrors(context.project, result, DataBundle.message("schema.error.title")) { it }
    }
  }

  private fun confirm(context: Context, text: String, title: String): Boolean =
    Messages.showYesNoDialog(context.project, text, title, Messages.getWarningIcon()) == Messages.YES

  /** Runs [read] with the session in the background, then [then] on the EDT. An error shows in a dialog. */
  private fun <T> background(context: Context, title: String, read: (DataSession) -> T, then: (T) -> Unit) {
    val sessions = DataSessions.getInstance(context.project)
    sessions.scope.launch {
      val result = runCatching { sessions.use(context.config.id, read) }
      withContext(Dispatchers.EDT) {
        result.onSuccess(then)
        result.onFailure { Messages.showErrorDialog(context.project, it.message ?: it.javaClass.simpleName, title) }
      }
    }
  }

  /**
   * Runs [statements] one after the other, after the write check of the connection. An error stops the rest. The
   * tree then reads [refresh] again. With [confirmed], the action asked the user already.
   */
  internal fun run(context: Context, statements: List<String>, refresh: DefaultMutableTreeNode?, confirmed: Boolean = false) {
    if (statements.isEmpty() || !ConnectionDecor.allowWrite(context.project, context.config.id, confirmed)) return
    background(context, DataBundle.message("schema.error.title"), { session -> statements.forEach(session::execute) }) {
      refresh?.let(context.explorer::refresh)
    }
  }
}
