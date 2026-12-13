package dev.restudio.data.log

import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.JBSplitter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.tree.TreeUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.console.QueryHistory
import dev.restudio.data.model.DataConnections
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

class QueryLogToolWindowFactory : ToolWindowFactory, DumbAware {
  override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
    val panel = QueryLogPanel(project)
    val content = ContentFactory.getInstance().createContent(panel, null, false)
    content.setDisposer(panel)
    toolWindow.contentManager.addContent(content)
  }
}

/**
 * The "Query Log" tool window, like the Services log of DataGrip. On the left: the connections, their tables and
 * consoles with the run time of the last query, and the saved console history. On the right: the log lines of the
 * selected row, or of all connections.
 */
class QueryLogPanel(private val project: Project) : SimpleToolWindowPanel(false, true), Disposable {
  /** The user object of a connection row. */
  internal data class ConnectionRow(val connectionId: String)

  /** The user object of a table or console row. */
  internal data class SourceRow(val source: QueryLog.Source)

  /** The user object of the row of the saved console history of a connection. */
  internal data class HistoryRow(val connectionId: String)

  private val log = QueryLog.getInstance(project)
  private val root = DefaultMutableTreeNode()
  private val model = DefaultTreeModel(root)
  internal val tree = Tree(model)
  private val console: ConsoleView = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
  private val pending = AtomicBoolean()

  /** The connections that the tree showed. A new connection opens; a known one keeps its state. */
  private val known = HashSet<ConnectionRow>()

  init {
    Disposer.register(this, console)
    tree.isRootVisible = false
    tree.showsRootHandles = true
    tree.cellRenderer = Renderer()
    tree.addTreeSelectionListener { showSelected() }
    val actions = DefaultActionGroup(
      object : DumbAwareAction(DataBundle.message("log.clear"), null, AllIcons.Actions.GC) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun actionPerformed(e: AnActionEvent) = log.clear()
      },
    )
    toolbar = ActionManager.getInstance().createActionToolbar("ReStudioQueryLog", actions, false).also { it.targetComponent = tree }.component
    val splitter = JBSplitter(false, 0.3f).apply {
      firstComponent = ScrollPaneFactory.createScrollPane(tree)
      secondComponent = console.component
    }
    setContent(splitter)
    log.addListener(this) { scheduleUpdate() }
    DataConnections.getInstance().addListener({ scheduleUpdate() }, this)
    update()
  }

  /** Many queries can come at once. The tree and the log update once for them, on the EDT. */
  private fun scheduleUpdate() {
    if (!pending.compareAndSet(false, true)) return
    ApplicationManager.getApplication().invokeLater({
      pending.set(false)
      update()
    }, project.disposed)
  }

  private fun update() {
    val selected = tree.selectionPath?.lastPathComponent?.let { (it as DefaultMutableTreeNode).userObject }
    val open = TreeUtil.collectExpandedUserObjects(tree).toSet()
    root.removeAllChildren()
    val sources = log.sources()
    val ids = (sources.keys + DataConnections.getInstance().all.map { it.id }.filter { QueryHistory.entries(it).isNotEmpty() }).distinct()
    for (id in ids) {
      val row = DefaultMutableTreeNode(ConnectionRow(id))
      sources[id].orEmpty().forEach { row.add(DefaultMutableTreeNode(SourceRow(it))) }
      if (QueryHistory.entries(id).isNotEmpty()) row.add(DefaultMutableTreeNode(HistoryRow(id)))
      root.add(row)
    }
    model.reload()
    var selectPath: TreePath? = null
    TreeUtil.treeNodeTraverser(root).forEach { node ->
      val item = (node as DefaultMutableTreeNode).userObject
      if (item is ConnectionRow && (item in open || item !in known)) tree.expandPath(TreePath(node.path))
      if (item is ConnectionRow) known += item
      if (item != null && sameRow(item, selected)) selectPath = TreePath(node.path)
    }
    if (selectPath != null) tree.selectionPath = selectPath else showSelected()
  }

  /** A source row stays selected when its last run time changes. */
  private fun sameRow(item: Any, selected: Any?): Boolean = when (item) {
    is SourceRow -> selected is SourceRow && selected.source.connectionId == item.source.connectionId && selected.source.name == item.source.name
    else -> item == selected
  }

  /** Shows the log lines of the selected row in the console. */
  private fun showSelected() {
    console.clear()
    when (val item = (tree.selectionPath?.lastPathComponent as? DefaultMutableTreeNode)?.userObject) {
      is HistoryRow -> QueryHistory.entries(item.connectionId).asReversed().forEach { entry ->
        printLine(entry.time, entry.text, ConsoleViewContentType.NORMAL_OUTPUT)
        if (entry.error != null) printLine(entry.time + entry.millis, entry.error, ConsoleViewContentType.ERROR_OUTPUT)
        else printLine(entry.time + entry.millis, DataBundle.message("log.done", QueryLog.duration(entry.millis)), ConsoleViewContentType.SYSTEM_OUTPUT)
      }
      is SourceRow -> log.entries(item.source.connectionId, item.source.name).forEach(::printEntry)
      is ConnectionRow -> log.entries(item.connectionId).forEach(::printEntry)
      else -> log.entries().forEach(::printEntry)
    }
  }

  private fun printEntry(entry: QueryLog.Entry) {
    val type = when (entry.kind) {
      QueryLog.Kind.ERROR -> ConsoleViewContentType.ERROR_OUTPUT
      QueryLog.Kind.QUERY -> ConsoleViewContentType.NORMAL_OUTPUT
      QueryLog.Kind.RESULT, QueryLog.Kind.INFO -> ConsoleViewContentType.SYSTEM_OUTPUT
    }
    val prefix = if (entry.kind == QueryLog.Kind.QUERY) connectionName(entry.connectionId) + "> " else ""
    printLine(entry.time, prefix + entry.text, type)
  }

  /** Prints one log line with its time. The next lines of a multi-line text are indented below the first line. */
  private fun printLine(time: Long, text: String, type: ConsoleViewContentType) {
    val stamp = "[" + QueryLog.time(time) + "] "
    console.print(stamp, ConsoleViewContentType.LOG_DEBUG_OUTPUT)
    console.print(text.trimEnd().replace("\n", "\n" + " ".repeat(stamp.length)) + "\n", type)
  }

  private fun connectionName(id: String): String = DataConnections.getInstance().find(id)?.name ?: id

  override fun dispose() = Unit

  private inner class Renderer : ColoredTreeCellRenderer() {
    override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
      when (val item = (value as? DefaultMutableTreeNode)?.userObject) {
        is ConnectionRow -> {
          icon = AllIcons.Nodes.DataSchema
          append(connectionName(item.connectionId))
        }
        is SourceRow -> {
          icon = if (item.source.name.endsWith(".sql") || item.source.name.contains("console", ignoreCase = true)) AllIcons.Debugger.Console
                 else AllIcons.Nodes.DataTables
          append(item.source.name)
          item.source.lastMillis?.let { append("  " + QueryLog.duration(it), SimpleTextAttributes.GRAYED_ATTRIBUTES) }
        }
        is HistoryRow -> {
          icon = AllIcons.Vcs.History
          append(DataBundle.message("log.history"))
          append("  " + QueryHistory.entries(item.connectionId).size, SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
      }
    }
  }
}
