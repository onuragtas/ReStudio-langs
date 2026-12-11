package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TreeUIHelper
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.tree.TreeUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataPasswords
import dev.restudio.data.model.DataSessions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JTree
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeWillExpandListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

class DataToolWindowFactory : ToolWindowFactory, DumbAware {
  override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
    val panel = DataExplorer(project)
    val content = ContentFactory.getInstance().createContent(panel, null, false)
    content.setDisposer(panel)
    toolWindow.contentManager.addContent(content)
  }
}

/** The user object of a connection row. */
class ConnectionItem(val config: ConnectionConfig)

/** The user object of a row below a connection. */
class NodeItem(val connectionId: String, val node: DataNode)

/** The user object of a row that shows a load state: "Loading…" or an error. */
class StateItem(val text: String, val error: Boolean)

/** The tree of the connections and their databases, schemas, tables and columns. The rows below a connection load on expand. */
class DataExplorer(private val project: Project) : SimpleToolWindowPanel(true, true), com.intellij.openapi.Disposable {
  private val root = DefaultMutableTreeNode()
  private val model = DefaultTreeModel(root)
  val tree = Tree(model)
  private val loaded = HashSet<DefaultMutableTreeNode>()

  init {
    tree.isRootVisible = false
    tree.showsRootHandles = true
    tree.cellRenderer = Renderer()
    TreeUIHelper.getInstance().installTreeSpeedSearch(tree)
    tree.addTreeWillExpandListener(object : TreeWillExpandListener {
      override fun treeWillExpand(event: TreeExpansionEvent) = load(event.path.lastPathComponent as DefaultMutableTreeNode)
      override fun treeWillCollapse(event: TreeExpansionEvent) = Unit
    })
    tree.addMouseListener(object : MouseAdapter() {
      override fun mouseClicked(e: MouseEvent) {
        if (e.clickCount == 2 && e.button == MouseEvent.BUTTON1) openSelected(preview = true)
      }
    })
    val actions = DefaultActionGroup(AddAction(), EditAction(), RemoveAction(), RefreshAction(), ConsoleAction(), DisconnectAction())
    toolbar = com.intellij.openapi.actionSystem.ActionManager.getInstance()
      .createActionToolbar("ReStudioData", actions, true).also { it.targetComponent = tree }.component
    PopupHandler.installPopupMenu(tree, actions, "ReStudioDataPopup")
    setContent(ScrollPaneFactory.createScrollPane(tree))
    DataConnections.getInstance().addListener({ reloadConnections() }, this)
    reloadConnections()
  }

  private fun reloadConnections() {
    val expanded = TreeUtil.collectExpandedUserObjects(tree).filterIsInstance<ConnectionItem>().map { it.config.id }.toSet()
    root.removeAllChildren()
    loaded.clear()
    for (config in DataConnections.getInstance().all.sortedBy { it.name.lowercase() }) {
      root.add(DefaultMutableTreeNode(ConnectionItem(config)).also { it.add(placeholder()) })
    }
    model.reload()
    for (i in 0 until root.childCount) {
      val child = root.getChildAt(i) as DefaultMutableTreeNode
      if ((child.userObject as ConnectionItem).config.id in expanded) tree.expandPath(TreePath(child.path))
    }
  }

  private fun placeholder() = DefaultMutableTreeNode(StateItem(DataBundle.message("node.loading"), false))

  private fun connectionId(node: DefaultMutableTreeNode): String? = when (val item = node.userObject) {
    is ConnectionItem -> item.config.id
    is NodeItem -> item.connectionId
    else -> null
  }

  /** Loads the children of [node] once. Refresh clears the loaded state. */
  private fun load(node: DefaultMutableTreeNode) {
    if (!loaded.add(node)) return
    val id = connectionId(node) ?: return
    val parent = (node.userObject as? NodeItem)?.node
    val sessions = DataSessions.getInstance(project)
    sessions.scope.launch {
      val result = runCatching { sessions.use(id) { it.children(parent) } }
      withContext(Dispatchers.EDT) {
        node.removeAllChildren()
        result.onSuccess { children ->
          for (child in children) {
            node.add(DefaultMutableTreeNode(NodeItem(id, child)).also { if (!child.leaf) it.add(placeholder()) })
          }
          if (children.isEmpty()) node.add(DefaultMutableTreeNode(StateItem(DataBundle.message("node.empty"), false)))
        }
        result.onFailure { e ->
          loaded.remove(node)
          node.add(DefaultMutableTreeNode(StateItem(e.message ?: e.javaClass.simpleName, true)))
        }
        model.nodeStructureChanged(node)
      }
    }
  }

  private fun selectedNode(): DefaultMutableTreeNode? = tree.selectionPath?.lastPathComponent as? DefaultMutableTreeNode

  private fun selectedConnection(): ConnectionConfig? {
    var node = selectedNode()
    while (node != null) {
      (node.userObject as? ConnectionItem)?.let { return it.config }
      node = node.parent as? DefaultMutableTreeNode
    }
    return null
  }

  /** Opens a console. With [preview], a table or a view opens with a query of its first rows. */
  fun openSelected(preview: Boolean) {
    val config = selectedConnection() ?: return
    val item = selectedNode()?.userObject as? NodeItem
    if (preview && (item == null || item.node.kind !in setOf(NodeKind.TABLE, NodeKind.VIEW, NodeKind.COLLECTION, NodeKind.KEY))) return
    val sessions = DataSessions.getInstance(project)
    sessions.scope.launch {
      val opened = runCatching { sessions.use(config.id) { it.consoleExtension to item?.node?.let(it::previewQuery) } }
      withContext(Dispatchers.EDT) {
        opened.onSuccess { (extension, query) ->
          DataConsoleEditor.open(project, config.id, config.name, extension, if (preview) query else null)
        }
        opened.onFailure { e ->
          Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, DataBundle.message("error.connect.title"))
        }
      }
    }
  }

  private fun refresh(node: DefaultMutableTreeNode) {
    connectionId(node)?.let { if (node.userObject is ConnectionItem) dev.restudio.data.completion.DataCompletionCache.getInstance(project).invalidate(it) }
    loaded.removeIf { it == node || it.isNodeAncestor(node) }
    node.removeAllChildren()
    node.add(placeholder())
    model.nodeStructureChanged(node)
    if (tree.isExpanded(TreePath(node.path))) load(node) else tree.expandPath(TreePath(node.path))
  }

  override fun dispose() = Unit

  private inner class Renderer : ColoredTreeCellRenderer() {
    override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
      when (val item = (value as? DefaultMutableTreeNode)?.userObject) {
        is ConnectionItem -> {
          icon = AllIcons.Nodes.DataSchema
          append(item.config.name)
          append("  " + item.config.location(), SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
        is NodeItem -> {
          icon = when (item.node.kind) {
            NodeKind.DATABASE, NodeKind.SCHEMA -> AllIcons.Nodes.DataSchema
            NodeKind.FOLDER -> AllIcons.Nodes.Folder
            NodeKind.TABLE, NodeKind.COLLECTION -> AllIcons.Nodes.DataTables
            NodeKind.VIEW -> AllIcons.Nodes.DataTables
            NodeKind.COLUMN -> AllIcons.Nodes.DataColumn
            NodeKind.KEY -> AllIcons.Nodes.Padlock
            NodeKind.OTHER -> AllIcons.Nodes.Property
          }
          append(item.node.name)
          item.node.detail?.let { append("  $it", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
        }
        is StateItem -> append(item.text, if (item.error) SimpleTextAttributes.ERROR_ATTRIBUTES else SimpleTextAttributes.GRAYED_ATTRIBUTES)
      }
    }
  }

  private abstract inner class Action(text: String, icon: javax.swing.Icon) : DumbAwareAction(text, null, icon) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private inner class AddAction : Action(DataBundle.message("action.add"), AllIcons.General.Add) {
    override fun actionPerformed(e: AnActionEvent) {
      val config = ConnectionConfig()
      val dialog = ConnectionDialog(project, config, null)
      if (!dialog.showAndGet()) return
      DataConnections.getInstance().save(config)
      saveSecrets(config.id, dialog)
    }
  }

  /** The password safe can block, so it runs in the background. */
  private fun saveSecrets(id: String, dialog: ConnectionDialog) {
    val password = dialog.password.ifEmpty { null }
    val sshSecret = dialog.sshSecret.ifEmpty { null }
    DataSessions.getInstance(project).scope.launch(Dispatchers.IO) {
      DataPasswords.set(id, password)
      DataPasswords.setSsh(id, sshSecret)
    }
  }

  private inner class EditAction : Action(DataBundle.message("action.edit"), AllIcons.Actions.Edit) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = selectedConnection() != null
    }

    override fun actionPerformed(e: AnActionEvent) {
      val config = selectedConnection() ?: return
      val sessions = DataSessions.getInstance(project)
      sessions.scope.launch {
        val (password, sshSecret) = withContext(Dispatchers.IO) { DataPasswords.get(config.id) to DataPasswords.getSsh(config.id) }
        withContext(Dispatchers.EDT) {
          val dialog = ConnectionDialog(project, config, password, sshSecret)
          if (!dialog.showAndGet()) return@withContext
          saveSecrets(config.id, dialog)
          sessions.scope.launch {
            sessions.disconnect(config.id)
            withContext(Dispatchers.EDT) { DataConnections.getInstance().save(config) }
          }
        }
      }
    }
  }

  private inner class RemoveAction : Action(DataBundle.message("action.remove"), AllIcons.General.Remove) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = selectedNode()?.userObject is ConnectionItem
    }

    override fun actionPerformed(e: AnActionEvent) {
      val config = (selectedNode()?.userObject as? ConnectionItem)?.config ?: return
      val answer = Messages.showYesNoDialog(project, DataBundle.message("action.remove.confirm", config.name),
                                            DataBundle.message("action.remove"), null)
      if (answer != Messages.YES) return
      val sessions = DataSessions.getInstance(project)
      sessions.scope.launch {
        sessions.disconnect(config.id)
        withContext(Dispatchers.EDT) { DataConnections.getInstance().remove(config.id) }
      }
    }
  }

  private inner class RefreshAction : Action(DataBundle.message("action.refresh"), AllIcons.Actions.Refresh) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = selectedNode()?.userObject.let { it is ConnectionItem || it is NodeItem }
    }

    override fun actionPerformed(e: AnActionEvent) {
      selectedNode()?.let(::refresh)
    }
  }

  private inner class ConsoleAction : Action(DataBundle.message("action.console"), AllIcons.Debugger.Console) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = selectedConnection() != null
    }

    override fun actionPerformed(e: AnActionEvent) = openSelected(preview = false)
  }

  private inner class DisconnectAction : Action(DataBundle.message("action.disconnect"), AllIcons.Actions.Suspend) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = selectedConnection()?.let { DataSessions.getInstance(project).isConnected(it.id) } == true
    }

    override fun actionPerformed(e: AnActionEvent) {
      val config = selectedConnection() ?: return
      val sessions = DataSessions.getInstance(project)
      sessions.scope.launch {
        sessions.disconnect(config.id)
        withContext(Dispatchers.EDT) {
          val node = (0 until root.childCount).map { root.getChildAt(it) as DefaultMutableTreeNode }
            .firstOrNull { (it.userObject as ConnectionItem).config.id == config.id } ?: return@withContext
          tree.collapsePath(TreePath(node.path))
          loaded.removeIf { it == node || it.isNodeAncestor(node) }
          node.removeAllChildren()
          node.add(placeholder())
          model.nodeStructureChanged(node)
        }
      }
    }
  }
}
