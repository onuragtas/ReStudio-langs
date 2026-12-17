package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.tree.TreeUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.consul.ConsulSession
import dev.restudio.data.consul.openConsulValue
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.ConnectionType
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.DataPasswords
import dev.restudio.data.model.DataSessions
import dev.restudio.data.redis.RedisCommandLine
import dev.restudio.data.redis.RedisKeyCommands
import dev.restudio.data.redis.RedisSession
import dev.restudio.data.redis.inDatabase
import dev.restudio.data.redis.redis
import dev.restudio.data.search.DataSearchIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.DropMode
import javax.swing.JComponent
import javax.swing.JTree
import javax.swing.TransferHandler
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

/** The user object of a group row. The connections of the group are below it. */
class GroupItem(val name: String, val count: Int)

/** The user object of a row that shows a load state: "Loading…" or an error. */
class StateItem(val text: String, val error: Boolean)

/** The tree of the connections and their databases, schemas, tables and columns. The rows below a connection load on expand. */
class DataExplorer(val project: Project) : SimpleToolWindowPanel(true, true), com.intellij.openapi.Disposable {
  private val root = DefaultMutableTreeNode()
  private val model = DefaultTreeModel(root)
  val tree = Tree(model)
  private val loaded = HashSet<DefaultMutableTreeNode>()

  /** The rows that a refresh found open. They open again when the new rows load. The key is the connection and the node path. */
  private val reopen = HashSet<Pair<String, Map<String, String>>>()

  /** The nodes whose children load now. */
  private val loading = HashSet<DefaultMutableTreeNode>()

  /** The calls that wait for the load of a node. [load] runs them when the load ends. */
  private val afterLoad = HashMap<DefaultMutableTreeNode, MutableList<() -> Unit>>()

  /** The kinds of objects and the Redis key patterns that the tree shows. */
  val filter: TreeFilter = loadFilter()

  /** The groups that the tree showed. A new group opens; a known group keeps its state. */
  private val knownGroups = HashSet<String>()

  /** The text box above the tree. The tree then shows only the objects whose names have the text, and their parents. */
  private val filterField = com.intellij.ui.SearchTextField(false).apply {
    textEditor.emptyText.text = DataBundle.message("tree.filter.text.hint")
    border = com.intellij.util.ui.JBUI.Borders.empty(2, 4)
  }

  /** The text of the tree filter. An empty text shows the whole tree. */
  var textFilter: String = ""
    private set

  /** The open rows before the text filter, so the tree opens them again when the filter text is removed. */
  private var openBeforeFilter: List<Any>? = null
  private var filterJob: kotlinx.coroutines.Job? = null

  init {
    tree.isRootVisible = false
    tree.showsRootHandles = true
    tree.cellRenderer = Renderer()
    tree.emptyText.text = DataBundle.message("tree.empty")
    tree.emptyText.appendLine(DataBundle.message("tree.empty.add"), SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { addConnection() }
    tree.emptyText.appendLine(DataBundle.message("tree.empty.import"), SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) {
      dev.restudio.data.discover.ConnectionImport.importFromProject(project)
    }
    // Typed text finds the rows that the tree shows. The up and down keys go to the previous and next match.
    com.intellij.ui.TreeSpeedSearch.installOn(tree, false) { path -> speedSearchText((path.lastPathComponent as? DefaultMutableTreeNode)?.userObject) }
    // The tooltip of a row shows the comment of its object.
    javax.swing.ToolTipManager.sharedInstance().registerComponent(tree)
    tree.addTreeWillExpandListener(object : TreeWillExpandListener {
      override fun treeWillExpand(event: TreeExpansionEvent) = load(event.path.lastPathComponent as DefaultMutableTreeNode)
      override fun treeWillCollapse(event: TreeExpansionEvent) = Unit
    })
    // A double-click opens a table, a collection or a key, and does not also expand it. It expands the other rows.
    tree.toggleClickCount = 0
    tree.addMouseListener(object : MouseAdapter() {
      override fun mouseClicked(e: MouseEvent) {
        if (e.clickCount != 2 || e.button != MouseEvent.BUTTON1) return
        val path = tree.getPathForLocation(e.x, e.y) ?: return
        val kind = ((path.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? NodeItem)?.node?.kind
        if (kind in OPENABLE) openSelected(preview = true)
        else if (tree.isExpanded(path)) tree.collapsePath(path) else tree.expandPath(path)
      }
    })
    // Enter opens the selected table, collection or key, like a double-click.
    tree.addKeyListener(object : java.awt.event.KeyAdapter() {
      override fun keyPressed(e: java.awt.event.KeyEvent) {
        if (e.keyCode == java.awt.event.KeyEvent.VK_ENTER && e.modifiersEx == 0) openSelected(preview = true)
      }
    })
    val base = listOf(AddAction().withShortcut(DataShortcut.ADD, tree), ImportAction(), EditAction(), RemoveAction(), RefreshAction().withShortcut(DataShortcut.REFRESH, tree), ConsoleAction(), DisconnectAction())
    val filterGroup = DefaultActionGroup(DataBundle.message("tree.filter"), true).apply {
      templatePresentation.icon = AllIcons.General.Filter
      templatePresentation.description = DataBundle.message("tree.filter.description")
      ObjectFilter.entries.forEach { add(FilterAction(it)) }
      addSeparator()
      add(RedisPatternAction())
    }
    val actions = DefaultActionGroup(base)
    actions.add(SelectOpenedAction())
    actions.addSeparator()
    actions.add(filterGroup)
    actions.add(dev.restudio.data.transfer.TransferActions.tasksAction(this))
    toolbar = com.intellij.openapi.actionSystem.ActionManager.getInstance()
      .createActionToolbar("ReStudioData", actions, true).also { it.targetComponent = tree }.component
    val popup = DefaultActionGroup(base.flatMap { if (it is ConsoleAction) listOf(it, NewConsoleAction()) else listOf(it) })
    popup.add(MoveToGroupAction())
    popup.addSeparator()
    popup.add(dev.restudio.data.consul.ApplyEnvironmentAction(this))
    popup.addSeparator()
    popup.addAll(RedisPatternAction(), NewRedisKeyAction(), RenameRedisKeyAction(), RedisTtlAction(), DeleteRedisKeysAction(), RedisServerAction())
    popup.addSeparator()
    popup.addAll(dev.restudio.data.schema.SchemaActions.create(this))
    popup.addAll(dev.restudio.data.admin.AdminActions.create(this))
    popup.addAll(dev.restudio.data.transfer.TransferActions.create(this))
    popup.addAll(dev.restudio.data.backup.BackupActions.create(this))
    popup.addSeparator()
    popup.addAll(SourceActions.create(this))
    popup.addSeparator()
    popup.add(RefreshIndexAction())
    installDeleteKey(popup)
    PopupHandler.installPopupMenu(tree, popup, "ReStudioDataPopup")
    installDragAndDrop()
    installTextFilter()
    setContent(javax.swing.JPanel(java.awt.BorderLayout()).apply {
      add(filterField, java.awt.BorderLayout.NORTH)
      add(ScrollPaneFactory.createScrollPane(tree), java.awt.BorderLayout.CENTER)
    })
    DataConnections.getInstance().addListener({ if (textFilter.isEmpty()) reloadConnections() else applyTextFilter(textFilter) }, this)
    reloadConnections()
  }

  /** The delete key of the data editors and the delete key of the IDE remove the selected rows. */
  private fun installDeleteKey(popup: DefaultActionGroup) {
    val manager = com.intellij.openapi.actionSystem.ActionManager.getInstance()
    val actions = popup.getChildren(manager).filter { it.templatePresentation.text in DELETE_TEXTS }
    val keys = listOf(DataShortcut.DELETE.actionId, com.intellij.openapi.actionSystem.IdeActions.ACTION_DELETE)
      .mapNotNull { manager.getAction(it)?.shortcutSet }.toTypedArray()
    DeleteRowsAction(tree, actions).registerCustomShortcutSet(com.intellij.openapi.actionSystem.CompositeShortcutSet(*keys), tree)
  }

  private fun installTextFilter() {
    tree.filterShortcut { filterField.textEditor }
    filterField.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
      // A paste over the selected text first removes the old text. The tree must not see this empty text: it would load
      // the whole tree and forget its open rows.
      override fun textChanged(e: javax.swing.event.DocumentEvent) = javax.swing.SwingUtilities.invokeLater {
        if (filterField.text.trim() != textFilter) applyTextFilter(filterField.text)
      }
    })
    filterField.textEditor.addKeyListener(object : java.awt.event.KeyAdapter() {
      override fun keyPressed(e: java.awt.event.KeyEvent) {
        when (e.keyCode) {
          // Escape removes the filter text; the down arrow goes to the rows.
          java.awt.event.KeyEvent.VK_ESCAPE -> if (filterField.text.isNotEmpty()) { filterField.text = ""; e.consume() }
          java.awt.event.KeyEvent.VK_DOWN -> {
            if (tree.selectionCount == 0 && tree.rowCount > 0) tree.setSelectionRow(0)
            tree.requestFocusInWindow()
            e.consume()
          }
        }
      }
    })
  }

  /**
   * Shows only the objects that [text] finds, with the rows above them. The objects come from the search index, so the
   * filter also finds the rows that the tree did not load. A connected Redis database also gets a `SCAN MATCH` with
   * the text, so the filter finds the keys that the index does not have. An empty text shows the whole tree again.
   */
  fun applyTextFilter(text: String) {
    val pattern = text.trim()
    filterJob?.cancel()
    if (pattern.isEmpty()) {
      if (textFilter.isEmpty()) return
      textFilter = ""
      val open = openBeforeFilter
      openBeforeFilter = null
      reloadConnections(open)
      return
    }
    if (textFilter.isEmpty()) openBeforeFilter = TreeUtil.collectExpandedUserObjects(tree)
    textFilter = pattern
    val sessions = DataSessions.getInstance(project)
    val configs = DataConnections.getInstance().all
    filterJob = sessions.scope.launch {
      kotlinx.coroutines.delay(FILTER_DELAY_MILLIS)
      val found = HashMap<String, MutableList<dev.restudio.data.search.IndexedObject>>()
      for (match in DataSearchIndex.getInstance().search(pattern, configs).take(MAX_FILTER_OBJECTS)) {
        found.getOrPut(match.config.id) { mutableListOf() } += match.item
      }
      for (config in configs.filter { it.kind == DataKind.REDIS && sessions.isConnected(it.id) }) {
        val keys = runCatching {
          sessions.use(config.id) { session -> session.redis()?.scanKeys(TreeFilter.redisGlob(pattern), MAX_FILTER_OBJECTS).orEmpty() }
        }.getOrDefault(emptyList())
        val list = found.getOrPut(config.id) { mutableListOf() }
        val known = list.map { it.node.kind to it.searchName }.toHashSet()
        dev.restudio.data.search.DataObjectIndexer.redisObjects(keys)
          .filter { dev.restudio.data.search.DataObjectMatcher.weight(pattern, it) != null && known.add(it.node.kind to it.searchName) }
          .forEach { list += it }
      }
      withContext(Dispatchers.EDT) {
        if (textFilter == pattern) showFiltered(TreeFilter.filtered(pattern, configs, found))
      }
    }
  }

  /** Builds the rows of the text filter. The rows above the found objects show only the found objects below them. */
  private fun showFiltered(connections: List<TreeFilter.FilteredConnection>) {
    root.removeAllChildren()
    loaded.clear()
    afterLoad.clear()
    val open = mutableListOf<DefaultMutableTreeNode>()
    val byConfig = connections.associateBy { it.config.id }
    for ((group, configs) in TreeFilter.groups(connections.map { it.config })) {
      val parent = if (group.isEmpty()) root else DefaultMutableTreeNode(GroupItem(group, configs.size)).also { root.add(it); open += it }
      for (config in configs) {
        val row = DefaultMutableTreeNode(ConnectionItem(config))
        parent.add(row)
        val objects = byConfig.getValue(config.id).objects
        // A connection that only matches by its name loads its rows on expand, as without the filter.
        if (objects.isEmpty()) {
          row.add(placeholder())
          continue
        }
        loaded += row
        open += row
        val rows = HashMap<Pair<DefaultMutableTreeNode, DataNode>, DefaultMutableTreeNode>()
        for (item in objects) {
          var above = row
          for (step in item.trail) {
            above = rows.getOrPut(above to step) {
              DefaultMutableTreeNode(NodeItem(config.id, step)).also { above.add(it); loaded += it; open += it }
            }
          }
          if (rows.containsKey(above to item.node)) continue
          val leaf = DefaultMutableTreeNode(NodeItem(config.id, item.node))
          rows[above to item.node] = leaf
          if (filter.canExpand(config.kind, item.node)) leaf.add(placeholder())
          above.add(leaf)
        }
      }
    }
    // The groups come before the connections without a group, as in the whole tree.
    val groups = (0 until root.childCount).map { root.getChildAt(it) as DefaultMutableTreeNode }.filter { it.userObject is GroupItem }
    groups.forEach { root.remove(it) }
    groups.asReversed().forEach { root.insert(it, 0) }
    if (connections.isEmpty()) root.add(DefaultMutableTreeNode(StateItem(DataBundle.message("tree.filter.text.none", textFilter), false)))
    model.reload()
    open.forEach { tree.expandPath(TreePath(it.path)) }
  }

  private fun reloadConnections(before: List<Any>? = null) {
    val open = before ?: TreeUtil.collectExpandedUserObjects(tree)
    val expanded = open.filterIsInstance<ConnectionItem>().map { it.config.id }.toSet()
    val openGroups = open.filterIsInstance<GroupItem>().map { it.name }.toSet()
    // The open folders and objects of each connection open again when the connection loads again.
    open.filterIsInstance<NodeItem>().forEach { reopen += it.connectionId to it.node.path }
    root.removeAllChildren()
    loaded.clear()
    afterLoad.clear()
    val groupRows = mutableListOf<DefaultMutableTreeNode>()
    for ((group, configs) in TreeFilter.groups(DataConnections.getInstance().all)) {
      val parent = if (group.isEmpty()) root else DefaultMutableTreeNode(GroupItem(group, configs.size)).also(groupRows::add)
      for (config in configs) parent.add(DefaultMutableTreeNode(ConnectionItem(config)).also { it.add(placeholder()) })
    }
    // The groups come before the connections without a group, like folders before files.
    groupRows.asReversed().forEach { root.insert(it, 0) }
    model.reload()
    for (row in groupRows) {
      val name = (row.userObject as GroupItem).name
      if (name in openGroups || knownGroups.add(name)) tree.expandPath(TreePath(row.path))
    }
    for (child in connectionNodes()) {
      if ((child.userObject as ConnectionItem).config.id in expanded) tree.expandPath(TreePath(child.path))
    }
  }

  /** The rows of the connections, in the groups and outside of them. */
  private fun connectionNodes(): List<DefaultMutableTreeNode> = buildList {
    for (i in 0 until root.childCount) {
      val child = root.getChildAt(i) as DefaultMutableTreeNode
      // The text filter can show a row that says that it found nothing. It is not a connection.
      if (child.userObject is GroupItem) (0 until child.childCount).forEach { add(child.getChildAt(it) as DefaultMutableTreeNode) }
      else if (child.userObject is ConnectionItem) add(child)
    }
  }

  private fun connectionRow(connectionId: String): DefaultMutableTreeNode? =
    connectionNodes().firstOrNull { (it.userObject as ConnectionItem).config.id == connectionId }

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
    val kind = (connectionNode(node).userObject as? ConnectionItem)?.config?.kind ?: return
    val pattern = if (kind == DataKind.REDIS) filter.pattern(id) else ""
    val sessions = DataSessions.getInstance(project)
    loading += node
    sessions.scope.launch {
      val result = runCatching { sessions.use(id) { session -> session.children(parent, pattern).filter { filter.accepts(kind, it) } } }
      // The search index of a connection follows the tree. It is built again when the connection loads.
      if (parent == null && result.isSuccess) DataSearchIndex.getInstance().refreshIfOld(project, id)
      withContext(Dispatchers.EDT) {
        loading -= node
        node.removeAllChildren()
        val again = mutableListOf<DefaultMutableTreeNode>()
        result.onSuccess { children ->
          for (child in children) {
            val expandable = filter.canExpand(kind, child)
            val row = DefaultMutableTreeNode(NodeItem(id, child)).also { if (expandable) it.add(placeholder()) }
            node.add(row)
            if (expandable && reopen.remove(id to child.path)) again += row
          }
          if (children.isEmpty()) node.add(DefaultMutableTreeNode(StateItem(DataBundle.message("node.empty"), false)))
        }
        result.onFailure { e ->
          loaded.remove(node)
          node.add(DefaultMutableTreeNode(StateItem(e.message ?: e.javaClass.simpleName, true)))
        }
        model.nodeStructureChanged(node)
        // The rows that were open before a refresh open again, after the structure change.
        again.forEach { tree.expandPath(TreePath(it.path)) }
        afterLoad.remove(node)?.forEach { it() }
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
    if (preview && (item == null || item.node.kind !in OPENABLE)) return
    openDataNode(project, config, item?.node, preview)
  }

  /**
   * Opens the rows of [steps] below the connection [connectionId] and selects the last one. Each step is a node of the
   * tree, found by its kind and its name. A step that is not in the tree stops the walk at its parent.
   */
  fun reveal(connectionId: String, steps: List<DataNode>) {
    val connection = connectionRow(connectionId) ?: return
    revealBelow(connection, steps)
  }

  private fun revealBelow(node: DefaultMutableTreeNode, steps: List<DataNode>) {
    if (steps.isEmpty()) select(node) else whenLoaded(node) { revealStep(node, steps) }
  }

  /** Opens [node] and runs [action] when its rows are there. When they do not load, it selects [node]. */
  private fun whenLoaded(node: DefaultMutableTreeNode, waited: Boolean = false, action: () -> Unit) {
    if (node in loading || node !in loaded) {
      // A second wait means that the load failed. A row without a placeholder never loads, for example when the filter
      // hides the columns. The walk stops at this node.
      if (node !in loading && (waited || node.childCount == 0)) {
        select(node)
        return
      }
      afterLoad.getOrPut(node) { mutableListOf() } += { whenLoaded(node, waited = true, action) }
      val path = TreePath(node.path)
      if (node !in loaded) {
        if (tree.isExpanded(path)) load(node) else tree.expandPath(path)
      }
      return
    }
    tree.expandPath(TreePath(node.path))
    action()
  }

  private fun revealStep(node: DefaultMutableTreeNode, steps: List<DataNode>) {
    val step = steps.first()
    val children = (0 until node.childCount).map { node.getChildAt(it) as DefaultMutableTreeNode }
    val child = children.firstOrNull {
      val found = (it.userObject as? NodeItem)?.node
      found != null && sameKind(found.kind, step.kind) && found.name == step.name
    }
    // The search index of Redis has the keys of the connection database. The tree can show them below its database node.
    val database = children.firstOrNull { (it.userObject as? NodeItem)?.node?.path?.get(RedisSession.DEFAULT) == "true" }
    // The columns of a SQL table are in its columns folder.
    val columns = children.firstOrNull { (it.userObject as? NodeItem)?.node?.let(dev.restudio.data.schema.SchemaObjects::isColumnsFolder) == true }
    when {
      child != null -> revealBelow(child, steps.drop(1))
      columns != null && step.kind in COLUMN_KINDS -> revealBelow(columns, steps)
      database != null && step.kind != NodeKind.DATABASE -> revealBelow(database, steps)
      else -> select(node)
    }
  }

  /** A column step also finds a key column, because the caller does not always know which one the column is. */
  private fun sameKind(found: NodeKind, step: NodeKind): Boolean =
    found == step || found in COLUMN_KINDS && step in COLUMN_KINDS

  /**
   * Selects the row of [target] below the connection [connectionId]. The walk loads only the rows on the way to the
   * object. With [column], it continues to the column of the object. An object that the tree does not show, for example
   * because of a filter, gives the selection of its nearest parent. A null [target] selects the connection row.
   */
  fun locate(connectionId: String, target: DataNode?, column: String? = null) {
    val connection = connectionRow(connectionId) ?: return
    if (target == null) select(connection)
    else locateBelow(connection, TreeTarget(target), listOfNotNull(column?.let { DataNode(NodeKind.COLUMN, it) }))
  }

  private fun locateBelow(node: DefaultMutableTreeNode, target: TreeTarget, columnStep: List<DataNode>): Unit = whenLoaded(node) {
    val children = (0 until node.childCount).map { node.getChildAt(it) as DefaultMutableTreeNode }
    fun find(accepts: (DataNode) -> Boolean) = children.firstOrNull { row -> (row.userObject as? NodeItem)?.node?.let(accepts) == true }
    val row = find(target::isAt)
    val parent = find(target::isBelow)
    when {
      row != null -> revealBelow(row, columnStep)
      parent != null -> locateBelow(parent, target, columnStep)
      else -> select(node)
    }
  }

  private fun select(node: DefaultMutableTreeNode) {
    val path = TreePath(node.path)
    tree.selectionPath = path
    // The tree does not scroll to the right for a long detail, because that hides the arrows and the names.
    TreeUtil.scrollToVisible(tree, path, false)
  }

  /** True when the tree shows the rows below the connection [connectionId]. */
  fun isConnectionLoaded(connectionId: String): Boolean = connectionRow(connectionId)?.let { it in loaded } == true

  /** Reads the rows below the connection [connectionId] again, for example after a schema change in the console. */
  fun refreshConnection(connectionId: String) {
    connectionRow(connectionId)?.let(::refresh)
  }

  /** The selected rows, without the rows below another selected row. */
  internal fun selectedRows(): List<DefaultMutableTreeNode> = TreeBulk.topRows(tree)

  /** The selected connections, or an empty list when another kind of row is selected too. */
  private fun selectedConnectionRows(): List<ConnectionConfig> {
    val items = selectedRows().map { (it.userObject as? ConnectionItem)?.config }
    return items.filterNotNull().takeIf { it.size == items.size }.orEmpty()
  }

  /** The connections of all the selected rows. */
  private fun connectionsOfSelection(): List<ConnectionConfig> =
    selectedRows().mapNotNull { (connectionNode(it).userObject as? ConnectionItem)?.config }.distinctBy { it.id }

  /**
   * The connection and the rows of the selection, when they are all below one connection and [accepts] takes each node.
   * An action on objects then never works on two databases at a time.
   */
  internal fun selectedObjects(accepts: (ConnectionConfig, DataNode) -> Boolean): Pair<ConnectionConfig, List<DefaultMutableTreeNode>>? {
    val rows = selectedRows()
    val config = connectionsOfSelection().singleOrNull() ?: return null
    return (config to rows).takeIf { rows.all { row -> (row.userObject as? NodeItem)?.node?.let { accepts(config, it) } == true } }
  }

  /** Reads the rows around [rows] again after a delete. The open rows stay open. */
  internal fun refreshAround(rows: List<DefaultMutableTreeNode>) {
    val parents = rows.mapNotNull { it.parent as? DefaultMutableTreeNode }.distinct()
    parents.filter { row -> parents.none { it !== row && row.isNodeAncestor(it) } }.forEach(::refresh)
  }

  /** The selected connection, the selected node below it (null for the connection row) and the selected row. */
  internal fun selection(): Triple<ConnectionConfig, DataNode?, DefaultMutableTreeNode>? {
    val row = selectedNode() ?: return null
    val config = selectedConnection() ?: return null
    return Triple(config, (row.userObject as? NodeItem)?.node, row)
  }

  internal fun refresh(node: DefaultMutableTreeNode) {
    // reloadRows keeps the open rows below the node, so a refresh after a change does not close the tree.
    val id = connectionId(node)
    id?.let { if (node.userObject is ConnectionItem) dev.restudio.data.completion.DataCompletionCache.getInstance(project).invalidate(it) }
    // A refresh can show new or removed tables, so the search index of the connection is built again.
    id?.let { DataSearchIndex.getInstance().rebuild(project, it) }
    reloadRows(node)
  }

  /** Reads the rows below [node] again. The open rows below it open again. */
  private fun reloadRows(node: DefaultMutableTreeNode) {
    val id = connectionId(node)
    if (id != null) {
      TreeUtil.collectExpandedUserObjects(tree, TreePath(node.path)).filterIsInstance<NodeItem>().forEach { reopen += id to it.node.path }
    }
    loaded.removeIf { it == node || it.isNodeAncestor(node) }
    node.removeAllChildren()
    node.add(placeholder())
    model.nodeStructureChanged(node)
    if (tree.isExpanded(TreePath(node.path))) load(node) else tree.expandPath(TreePath(node.path))
  }

  override fun dispose() = Unit

  /** The text of a row that the speed search compares with the typed text: the name, without the details. */
  private fun speedSearchText(item: Any?): String? = when (item) {
    is GroupItem -> item.name
    is ConnectionItem -> item.config.name
    is NodeItem -> item.node.name
    else -> null
  }

  private inner class Renderer : ColoredTreeCellRenderer() {
    override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
      toolTipText = null
      when (val item = (value as? DefaultMutableTreeNode)?.userObject) {
        is GroupItem -> {
          icon = AllIcons.Nodes.Folder
          append(item.name)
          append("  " + item.count, SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
        is ConnectionItem -> {
          val config = item.config
          val color = ConnectionDecor.color(config)
          icon = if (color == null) AllIcons.Nodes.DataSchema else com.intellij.ui.RowIcon(AllIcons.Nodes.DataSchema, com.intellij.util.ui.ColorIcon(8, color))
          append(config.name)
          if (config.connectionType != ConnectionType.NONE) {
            append("  " + ConnectionDecor.typeName(config.connectionType), SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, color?.let(ConnectionDecor::tagColor)))
          }
          append("  " + config.location(), SimpleTextAttributes.GRAYED_ATTRIBUTES)
          filter.pattern(config.id).takeIf { it.isNotEmpty() && config.kind == DataKind.REDIS }?.let {
            append("  " + DataBundle.message("tree.filter.redis.active", it), SimpleTextAttributes.GRAY_ITALIC_ATTRIBUTES)
          }
        }
        is NodeItem -> {
          icon = when (item.node.kind) {
            NodeKind.DATABASE, NodeKind.SCHEMA -> AllIcons.Nodes.DataSchema
            NodeKind.FOLDER -> AllIcons.Nodes.Folder
            NodeKind.TABLE, NodeKind.COLLECTION -> AllIcons.Nodes.DataTables
            NodeKind.VIEW -> AllIcons.Nodes.DataTables
            NodeKind.COLUMN -> AllIcons.Nodes.DataColumn
            // A Redis key shows its type as a colored letter; a SQL primary key column keeps the lock.
            // A primary key column is a key too, and the path of a SQL object also has a "type".
            NodeKind.KEY -> item.node.path[ConsulSession.KEY]?.let { com.intellij.openapi.fileTypes.FileTypeManager.getInstance().getFileTypeByFileName(item.node.name).icon }
                            ?: item.node.path.takeIf { RedisSession.KEY in it }?.get(RedisSession.TYPE)?.let(RedisTypeColors::icon) ?: AllIcons.Nodes.Padlock
            NodeKind.OTHER -> if (item.node.path[dev.restudio.data.schema.SchemaObjects.OBJECT_TYPE] == dev.restudio.data.schema.SchemaObjects.PRIMARY_KEY) AllIcons.Nodes.Padlock
                              else AllIcons.Nodes.Property
          }
          append(item.node.name)
          item.node.detail?.let { append("  $it", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
          toolTipText = item.node.comment
        }
        is StateItem -> append(item.text, if (item.error) SimpleTextAttributes.ERROR_ATTRIBUTES else SimpleTextAttributes.GRAYED_ATTRIBUTES)
      }
      com.intellij.ui.speedSearch.SpeedSearchUtil.applySpeedSearchHighlighting(tree, this, true, selected)
    }
  }

  private abstract inner class Action(text: String, icon: javax.swing.Icon) : DumbAwareAction(text, null, icon) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private inner class AddAction : Action(DataBundle.message("action.add"), AllIcons.General.Add) {
    override fun actionPerformed(e: AnActionEvent) = addConnection()
  }

  private fun addConnection() {
    val config = ConnectionConfig()
    val dialog = ConnectionDialog(project, config, null)
    if (!dialog.showAndGet()) return
    DataConnections.getInstance().save(config)
    saveSecrets(config.id, dialog)
  }

  private inner class ImportAction : Action(DataBundle.message("discover.action"), AllIcons.ToolbarDecorator.Import) {
    init {
      templatePresentation.description = DataBundle.message("discover.action.description")
    }

    override fun actionPerformed(e: AnActionEvent) = dev.restudio.data.discover.ConnectionImport.importFromProject(project)
  }

  /** The password safe can block, so it runs in the background. */
  private fun saveSecrets(id: String, dialog: ConnectionDialog) {
    val password = dialog.password.ifEmpty { null }
    val sshSecret = dialog.sshSecret.ifEmpty { null }
    val proxyPassword = dialog.proxyPassword.ifEmpty { null }
    DataSessions.getInstance(project).scope.launch(Dispatchers.IO) {
      DataPasswords.set(id, password)
      DataPasswords.setSsh(id, sshSecret)
      DataPasswords.setProxy(id, proxyPassword)
    }
  }

  private inner class EditAction : Action(DataBundle.message("action.edit"), AllIcons.Actions.Edit) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = connectionsOfSelection().size == 1
    }

    override fun actionPerformed(e: AnActionEvent) {
      val config = selectedConnection() ?: return
      val sessions = DataSessions.getInstance(project)
      sessions.scope.launch {
        val (password, sshSecret, proxyPassword) = withContext(Dispatchers.IO) { Triple(DataPasswords.get(config.id), DataPasswords.getSsh(config.id), DataPasswords.getProxy(config.id)) }
        withContext(Dispatchers.EDT) {
          val dialog = ConnectionDialog(project, config, password, sshSecret, proxyPassword)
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
      e.presentation.isEnabled = selectedConnectionRows().isNotEmpty()
    }

    override fun actionPerformed(e: AnActionEvent) {
      val configs = selectedConnectionRows().ifEmpty { return }
      val question = configs.singleOrNull()?.let { DataBundle.message("action.remove.confirm", it.name) }
                     ?: DataBundle.message("action.remove.confirm.many", configs.size, TreeBulk.list(configs.map { it.name }))
      if (Messages.showYesNoDialog(project, question, DataBundle.message("action.remove"), null) != Messages.YES) return
      val sessions = DataSessions.getInstance(project)
      sessions.scope.launch {
        configs.forEach { sessions.disconnect(it.id) }
        withContext(Dispatchers.EDT) { configs.forEach { DataConnections.getInstance().remove(it.id) } }
      }
    }
  }

  /** Selects in the tree the object of the selected editor: a table, a column of a table, a collection, a key or a console. */
  private inner class SelectOpenedAction : Action(DataBundle.message("action.select.opened"), AllIcons.General.Locate) {
    init {
      templatePresentation.description = DataBundle.message("action.select.opened.description")
    }

    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = openedObject() != null
    }

    override fun actionPerformed(e: AnActionEvent) {
      val (connectionId, target, column) = openedObject() ?: return
      locate(connectionId, target, column)
      tree.requestFocusInWindow()
    }

    private fun openedObject(): Triple<String, DataNode?, String?>? {
      val editor = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).selectedEditor
      return when (val file = editor?.file) {
        is TableDataFile -> Triple(file.connectionId, file.node, (editor as? TableDataEditor)?.selectedColumnName())
        is SourceFile -> Triple(file.connectionId, file.node, null)
        is RedisKeyFile -> {
          val path = mapOf(RedisSession.KEY to file.key) + listOfNotNull(file.db?.let { RedisSession.DB to it.toString() })
          Triple(file.connectionId, DataNode(NodeKind.KEY, file.key, path), null)
        }
        is DataConsoleFile -> Triple(file.connectionId, null, null)
        else -> null
      }
    }
  }

  private inner class RefreshAction : Action(DataBundle.message("action.refresh"), AllIcons.Actions.Refresh) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = refreshable().isNotEmpty()
    }

    private fun refreshable() = selectedRows().filter { it.userObject is ConnectionItem || it.userObject is NodeItem }

    override fun actionPerformed(e: AnActionEvent) {
      refreshable().forEach(::refresh)
    }
  }

  /** Builds the search index of the selected connection again, and shows the object count in the status bar. */
  private inner class RefreshIndexAction : Action(DataBundle.message("search.index.refresh"), AllIcons.Actions.Find) {
    init {
      templatePresentation.description = DataBundle.message("search.index.refresh.description")
    }

    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = selectedConnection() != null
    }

    override fun actionPerformed(e: AnActionEvent) {
      val config = selectedConnection() ?: return
      DataSearchIndex.getInstance().rebuild(project, config.id) { result ->
        val text = result.fold(
          { index -> DataBundle.message(if (index.truncated) "search.index.done.truncated" else "search.index.done", config.name, index.objects.size) },
          { error -> DataBundle.message("search.index.failed", config.name, error.message ?: error.javaClass.simpleName) },
        )
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater({ StatusBar.Info.set(text, project) }, project.disposed)
      }
    }
  }

  private inner class ConsoleAction : Action(DataBundle.message("action.console"), AllIcons.Debugger.Console) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = selectedConnection()?.kind?.hasConsole == true
    }

    override fun actionPerformed(e: AnActionEvent) = openSelected(preview = false)
  }

  /** Opens one more console of the selected connection. */
  private inner class NewConsoleAction : Action(DataBundle.message("action.console.new"), AllIcons.General.Add) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = selectedConnection()?.kind?.hasConsole == true
    }

    override fun actionPerformed(e: AnActionEvent) {
      val config = selectedConnection() ?: return
      val sessions = DataSessions.getInstance(project)
      sessions.scope.launch {
        val extension = runCatching { sessions.use(config.id) { it.consoleExtension } }
        withContext(Dispatchers.EDT) {
          extension.onSuccess { DataConsoleEditor.openNew(project, config.id, config.name, it) }
          extension.onFailure { Messages.showErrorDialog(project, it.message ?: it.javaClass.simpleName, DataBundle.message("error.connect.title")) }
        }
      }
    }
  }

  private inner class DisconnectAction : Action(DataBundle.message("action.disconnect"), AllIcons.Actions.Suspend) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = connected().isNotEmpty()
    }

    private fun connected() = connectionsOfSelection().filter { DataSessions.getInstance(project).isConnected(it.id) }

    override fun actionPerformed(e: AnActionEvent) {
      for (config in connected()) {
        // A pending transaction ends first with the choice of the user.
        dev.restudio.data.grid.TransactionActions.resolveBeforeDisconnect(project, config.id) { disconnect(config) }
      }
    }

    private fun disconnect(config: ConnectionConfig) {
      val sessions = DataSessions.getInstance(project)
      sessions.scope.launch {
        sessions.disconnect(config.id)
        withContext(Dispatchers.EDT) {
          val node = connectionRow(config.id) ?: return@withContext
          tree.collapsePath(TreePath(node.path))
          loaded.removeIf { it == node || it.isNodeAncestor(node) }
          node.removeAllChildren()
          node.add(placeholder())
          model.nodeStructureChanged(node)
        }
      }
    }
  }

  // The groups and the filter of the tree.

  /** Loads the rows of each loaded connection again with the new filter. A closed connection loads on its next expand. */
  private fun applyFilter(connectionId: String? = null) {
    saveFilter()
    for (row in connectionNodes()) {
      val id = (row.userObject as ConnectionItem).config.id
      if (connectionId != null && id != connectionId) continue
      model.nodeChanged(row)
      if (row !in loaded) continue
      if (tree.isExpanded(TreePath(row.path))) {
        reloadRows(row)
      }
      else {
        loaded.removeIf { it == row || it.isNodeAncestor(row) }
        row.removeAllChildren()
        row.add(placeholder())
        model.nodeStructureChanged(row)
      }
    }
  }

  private fun loadFilter(): TreeFilter {
    val properties = PropertiesComponent.getInstance(project)
    val hidden = properties.getList(HIDDEN_KEY).orEmpty().mapNotNull { name -> ObjectFilter.entries.firstOrNull { it.name == name } }.toSet()
    val patterns = properties.getList(PATTERNS_KEY).orEmpty().filter { '\t' in it }
      .associateTo(HashMap()) { it.substringBefore('\t') to it.substringAfter('\t') }
    return TreeFilter(hidden, patterns)
  }

  private fun saveFilter() {
    val properties = PropertiesComponent.getInstance(project)
    properties.setList(HIDDEN_KEY, filter.hidden.map { it.name }.sorted())
    val ids = DataConnections.getInstance().all.map { it.id }.toSet()
    properties.setList(PATTERNS_KEY, filter.redisPatterns.filter { it.key in ids && it.value.isNotEmpty() }.map { "${it.key}\t${it.value}" }.sorted())
  }

  /** Moves the connection [id] into [group]. An empty group is no group. */
  private fun moveToGroup(id: String, group: String) {
    val connections = DataConnections.getInstance()
    val config = connections.find(id) ?: return
    if (config.group.trim() == group.trim()) return
    config.group = group.trim()
    connections.save(config)
  }

  /** A connection row can move onto a group row, onto a connection row of another group, or onto the empty area (no group). */
  private fun installDragAndDrop() {
    tree.dragEnabled = true
    tree.dropMode = DropMode.ON
    tree.transferHandler = object : TransferHandler() {
      override fun getSourceActions(c: JComponent) = MOVE

      override fun createTransferable(c: JComponent): Transferable? {
        val configs = selectedConnectionRows().ifEmpty { return null }
        return StringSelection(DRAG_PREFIX + configs.joinToString("\n") { it.id })
      }

      override fun canImport(support: TransferSupport): Boolean =
        support.isDrop && support.isDataFlavorSupported(DataFlavor.stringFlavor) && dropGroup(support) != null

      override fun importData(support: TransferSupport): Boolean {
        if (!canImport(support)) return false
        val text = runCatching { support.transferable.getTransferData(DataFlavor.stringFlavor) as String }.getOrNull() ?: return false
        if (!text.startsWith(DRAG_PREFIX)) return false
        val group = dropGroup(support) ?: return false
        text.removePrefix(DRAG_PREFIX).lines().forEach { moveToGroup(it, group) }
        return true
      }

      /** The group under the drop point, or "" for no group, or null when the point is below a connection. */
      private fun dropGroup(support: TransferSupport): String? {
        val path = (support.dropLocation as? JTree.DropLocation)?.path ?: return ""
        return when (val item = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject) {
          is GroupItem -> item.name
          is ConnectionItem -> item.config.group.trim()
          else -> null
        }
      }
    }
  }

  private inner class MoveToGroupAction : Action(DataBundle.message("action.move.group"), AllIcons.Nodes.Folder) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = selectedConnectionRows().isNotEmpty()
    }

    override fun actionPerformed(e: AnActionEvent) {
      val configs = selectedConnectionRows().ifEmpty { return }
      val prompt = configs.singleOrNull()?.let { DataBundle.message("action.move.group.prompt", it.name) }
                   ?: DataBundle.message("action.move.group.prompt.many", configs.size)
      val groups = (listOf("") + DataConnections.getInstance().all.map { it.group.trim() }.filter { it.isNotEmpty() }.distinct().sorted()).toTypedArray()
      val group = Messages.showEditableChooseDialog(prompt, DataBundle.message("action.move.group.title"),
                                                    null, groups, configs.first().group, null) ?: return
      configs.forEach { moveToGroup(it.id, group) }
    }
  }

  /** Shows or hides one kind of objects in the tree. */
  private inner class FilterAction(private val kind: ObjectFilter) : ToggleAction(DataBundle.message(kind.messageKey)), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun isSelected(e: AnActionEvent) = kind !in filter.hidden

    override fun setSelected(e: AnActionEvent, state: Boolean) {
      filter.hidden = if (state) filter.hidden - kind else filter.hidden + kind
      applyFilter()
    }
  }

  /** Sets the key pattern of the selected Redis connection. */
  private inner class RedisPatternAction : Action(DataBundle.message("tree.filter.redis"), AllIcons.General.Filter) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = selectedConnection()?.kind == DataKind.REDIS
    }

    override fun actionPerformed(e: AnActionEvent) {
      val config = selectedConnection()?.takeIf { it.kind == DataKind.REDIS } ?: return
      val pattern = Messages.showInputDialog(project, DataBundle.message("tree.filter.redis.prompt", config.name), DataBundle.message("tree.filter.redis.title"),
                                             null, filter.pattern(config.id), null)?.trim() ?: return
      if (pattern.isEmpty()) filter.redisPatterns.remove(config.id) else filter.redisPatterns[config.id] = pattern
      applyFilter(config.id)
      connectionRow(config.id)?.let { row ->
        if (!tree.isExpanded(TreePath(row.path))) tree.expandPath(TreePath(row.path))
      }
    }
  }

  // The key actions of a Redis connection. They run the commands of RedisKeyCommands through the session.

  /** The selected row of a Redis connection: the connection, a key group or a key. */
  private fun selectedRedis(): Pair<ConnectionConfig, DefaultMutableTreeNode>? {
    val config = selectedConnection()?.takeIf { it.kind == DataKind.REDIS } ?: return null
    return config to (selectedNode() ?: return null)
  }

  private fun selectedRedisKey(): DataNode? =
    (selectedRedis()?.second?.userObject as? NodeItem)?.node?.takeIf { it.kind == NodeKind.KEY && tree.selectionCount == 1 }

  /** The selected rows of one Redis connection, when they are all of [kinds]. */
  private fun selectedRedisRows(vararg kinds: NodeKind): Pair<ConnectionConfig, List<DefaultMutableTreeNode>>? =
    selectedObjects { config, node -> config.kind == DataKind.REDIS && node.kind in kinds }

  /** Runs [command] on [keys], each in its database, then refreshes the rows around [rows]. The caller asked the user already. */
  private fun runOnKeys(config: ConnectionConfig, rows: List<DefaultMutableTreeNode>, keys: List<Pair<Int?, String>>, confirmed: Boolean,
                        command: (String) -> String) {
    if (!ConnectionDecor.allowWrite(project, config.id, confirmed)) return
    val sessions = DataSessions.getInstance(project)
    sessions.scope.launch {
      val result = runCatching {
        sessions.use(config.id) { session ->
          for ((db, inDb) in keys.groupBy({ it.first }, { it.second })) {
            val target = session.inDatabase(db)
            inDb.forEach { target.execute(command(it)) }
          }
        }
      }
      withContext(Dispatchers.EDT) {
        result.onFailure { e -> Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, DataBundle.message("redis.key.error.title")) }
        // The rows above show the key counts, so the connection loads again. The open rows stay open.
        rows.firstOrNull()?.let { refresh(connectionNode(it)) }
      }
    }
  }

  /** The Redis database of [node], or null for the database of the connection. */
  private fun redisDb(node: DefaultMutableTreeNode): Int? = (node.userObject as? NodeItem)?.node?.path?.get(RedisSession.DB)?.toIntOrNull()

  /** True when the selected Redis connection can change. A read-only connection shows its key actions disabled. */
  private fun redisWritable(): Boolean = selectedRedis()?.first?.readOnly == false

  /**
   * Runs [commands] one after the other, then refreshes [node]. An error stops the rest and shows its message. A
   * protected connection asks first, unless the action [confirmed] the change already.
   */
  private fun runRedis(config: ConnectionConfig, node: DefaultMutableTreeNode, db: Int?, confirmed: Boolean = false, commands: (DataSession) -> List<String>) {
    if (!ConnectionDecor.allowWrite(project, config.id, confirmed)) return
    val sessions = DataSessions.getInstance(project)
    sessions.scope.launch {
      val result = runCatching {
        sessions.use(config.id) { session -> session.inDatabase(db).let { target -> commands(target).map(target::execute) } }
      }
      withContext(Dispatchers.EDT) {
        result.onFailure { e -> Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, DataBundle.message("redis.key.error.title")) }
        // The parent row shows the key count of the group, so it loads again too. The open rows stay open.
        refresh((node.parent as? DefaultMutableTreeNode)?.takeIf { node.userObject is NodeItem } ?: node)
      }
    }
  }

  /** The row of the connection of [node]. */
  private fun connectionNode(node: DefaultMutableTreeNode): DefaultMutableTreeNode {
    var current = node
    while (current.userObject !is ConnectionItem) current = current.parent as? DefaultMutableTreeNode ?: return node
    return current
  }

  /** The node to refresh after a change of a key: the group of the key, or the connection. */
  private fun groupOf(node: DefaultMutableTreeNode): DefaultMutableTreeNode =
    if ((node.userObject as? NodeItem)?.node?.kind == NodeKind.KEY) node.parent as DefaultMutableTreeNode else node

  private inner class NewRedisKeyAction : Action(DataBundle.message("redis.key.new"), AllIcons.General.Add) {
    override fun update(e: AnActionEvent) {
      e.presentation.isVisible = selectedRedis() != null
      e.presentation.isEnabled = redisWritable()
    }

    override fun actionPerformed(e: AnActionEvent) {
      val (config, node) = selectedRedis() ?: return
      val db = redisDb(node)
      val group = groupOf(node)
      val prefix = (group.userObject as? NodeItem)?.node?.path?.get(RedisSession.PREFIX).orEmpty()
      val dialog = RedisKeyDialog(project, prefix)
      if (!dialog.showAndGet()) return
      val key = dialog.keyName
      val sessions = DataSessions.getInstance(project)
      sessions.scope.launch {
        val exists = runCatching {
          sessions.use(config.id) { (it.inDatabase(db).execute("EXISTS ${RedisCommandLine.quote(key)}") as? QueryResult.Message)?.text == "1" }
        }
          .getOrDefault(false)
        withContext(Dispatchers.EDT) {
          if (exists && Messages.showYesNoDialog(project, DataBundle.message("redis.key.exists", key), DataBundle.message("redis.key.new.title"), null) != Messages.YES) {
            return@withContext
          }
          val target = if (key.startsWith(prefix)) group else connectionNode(node)
          runRedis(config, target, db) { listOfNotNull(if (exists) RedisKeyCommands.delete(key) else null) + dialog.commands }
        }
      }
    }
  }

  private inner class RenameRedisKeyAction : Action(DataBundle.message("redis.key.rename"), AllIcons.Actions.Edit) {
    override fun update(e: AnActionEvent) {
      e.presentation.isVisible = selectedRedisKey() != null
      e.presentation.isEnabled = redisWritable()
    }

    override fun actionPerformed(e: AnActionEvent) {
      val (config, node) = selectedRedis() ?: return
      val key = selectedRedisKey()?.path?.get(RedisSession.KEY) ?: return
      val newName = Messages.showInputDialog(project, DataBundle.message("redis.key.rename.prompt", key), DataBundle.message("redis.key.rename.title"), null, key, null)
        ?.trim()?.takeIf { it.isNotEmpty() && it != key } ?: return
      runRedis(config, connectionNode(node), redisDb(node)) { session ->
        val reply = session.execute(RedisKeyCommands.rename(key, newName))
        require((reply as? QueryResult.Message)?.text != "0") { DataBundle.message("redis.key.exists.rename", newName) }
        emptyList()
      }
    }
  }

  private inner class RedisTtlAction : Action(DataBundle.message("redis.key.ttl.action"), AllIcons.Vcs.History) {
    override fun update(e: AnActionEvent) {
      e.presentation.isVisible = selectedRedisRows(NodeKind.KEY) != null
      e.presentation.isEnabled = redisWritable()
    }

    override fun actionPerformed(e: AnActionEvent) {
      val (config, rows) = selectedRedisRows(NodeKind.KEY) ?: return
      val keys = rows.mapNotNull { row -> (row.userObject as? NodeItem)?.node?.path?.get(RedisSession.KEY)?.let { redisDb(row) to it } }
      val prompt = keys.singleOrNull()?.let { DataBundle.message("redis.key.ttl.prompt", it.second) } ?: DataBundle.message("redis.key.ttl.prompt.many", keys.size)
      val text = Messages.showInputDialog(project, prompt, DataBundle.message("redis.key.ttl.title"), null, "", null)
        ?.trim() ?: return
      val ttl = if (text.isEmpty()) null else text.toLongOrNull()?.takeIf { it > 0 }
      if (text.isNotEmpty() && ttl == null) {
        Messages.showErrorDialog(project, DataBundle.message("redis.key.error.ttl"), DataBundle.message("redis.key.error.title"))
        return
      }
      runOnKeys(config, rows, keys, confirmed = false) { RedisKeyCommands.ttl(it, ttl) }
    }
  }

  private inner class DeleteRedisKeysAction : Action(DataBundle.message("redis.key.delete"), AllIcons.General.Remove) {
    override fun update(e: AnActionEvent) {
      e.presentation.isVisible = selectedRedisRows(NodeKind.KEY, NodeKind.FOLDER) != null
      e.presentation.isEnabled = redisWritable()
    }

    override fun actionPerformed(e: AnActionEvent) {
      val (config, rows) = selectedRedisRows(NodeKind.KEY, NodeKind.FOLDER) ?: return
      val items = rows.mapNotNull { row -> (row.userObject as? NodeItem)?.node?.let { redisDb(row) to it } }
      val sessions = DataSessions.getInstance(project)
      sessions.scope.launch {
        // A group deletes all the keys below it. The tree reads them with SCAN, so a group has at most SCAN_LIMIT keys at a time.
        val keys = runCatching {
          sessions.use(config.id) { session -> items.flatMap { (db, item) -> keysBelow(session, item).map { db to it } }.distinct() }
        }
        withContext(Dispatchers.EDT) {
          val list = keys.getOrElse { e ->
            Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, DataBundle.message("redis.key.error.title"))
            return@withContext
          }
          if (list.isEmpty()) return@withContext
          val item = items.singleOrNull()?.second
          val question = when (item?.kind) {
            null -> DataBundle.message("redis.key.delete.many", list.size, TreeBulk.list(list.map { it.second }))
            NodeKind.KEY -> DataBundle.message("redis.key.delete.one", list.single().second)
            else -> DataBundle.message("redis.key.delete.group", list.size, item.path[RedisSession.PREFIX].orEmpty())
          }
          if (Messages.showYesNoDialog(project, question, DataBundle.message("redis.key.delete.title"), Messages.getWarningIcon()) != Messages.YES) return@withContext
          runOnKeys(config, rows, list, confirmed = true, RedisKeyCommands::delete)
        }
      }
    }

    private fun keysBelow(session: DataSession, node: DataNode): List<String> =
      if (node.kind == NodeKind.KEY) listOfNotNull(node.path[RedisSession.KEY])
      else session.children(node).flatMap { if (it.kind == NodeKind.KEY || it.kind == NodeKind.FOLDER) keysBelow(session, it) else emptyList() }
  }

  /** Opens the server editor of the selected Redis connection: info, slow log, clients, memory and Pub/Sub. */
  private inner class RedisServerAction : Action(DataBundle.message("redis.server.action"), AllIcons.Nodes.DataSchema) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabledAndVisible = selectedRedis() != null
    }

    override fun actionPerformed(e: AnActionEvent) {
      val (config, _) = selectedRedis() ?: return
      RedisServerFile.open(project, config.id, config.name)
    }
  }
}

private const val HIDDEN_KEY = "restudio.data.tree.hidden"
private const val PATTERNS_KEY = "restudio.data.tree.redis.patterns"
/** The actions that delete the selected rows. The delete key runs the one that fits. */
private val DELETE_TEXTS = listOf("action.remove", "schema.drop", "redis.key.delete", "elastic.index.delete").map { DataBundle.message(it) }
private const val DRAG_PREFIX = "restudio-data-connection:"

/** The kinds whose tables open in the data editor ([TableDataEditor]). */
private val SQL_KINDS = setOf(DataKind.POSTGRESQL, DataKind.MYSQL, DataKind.SQLITE, DataKind.ORACLE, DataKind.SQLSERVER)

/** The kinds of the column rows of a table. */
private val COLUMN_KINDS = setOf(NodeKind.COLUMN, NodeKind.KEY)

/** The wait after a key press in the filter box, so a fast typist does not start a search for each letter. */
private const val FILTER_DELAY_MILLIS = 250L

/** At most this many found objects show in the tree for the filter text. */
private const val MAX_FILTER_OBJECTS = 1000

/** The rows that a double-click opens in an editor. */
internal val OPENABLE = setOf(NodeKind.TABLE, NodeKind.VIEW, NodeKind.COLLECTION, NodeKind.KEY)

/**
 * Opens [node] of [config] as a double-click in the tree does. A Redis key opens in the key editor, a SQL table or view
 * in the data editor, and the other nodes in a console with their preview query. With [preview] false, or without a
 * node, an empty console opens.
 */
internal fun openDataNode(project: Project, config: ConnectionConfig, node: DataNode?, preview: Boolean) {
  // A Redis key opens in its own editor, with the value view of its type.
  val redisKey = node?.takeIf { preview && config.kind == DataKind.REDIS && it.kind == NodeKind.KEY }?.path?.get(RedisSession.KEY)
  if (redisKey != null) {
    RedisKeyFile.open(project, config.id, config.name, redisKey, node.path[RedisSession.DB]?.toIntOrNull())
    return
  }
  val consulKey = node?.path?.get(ConsulSession.KEY)
  if (consulKey != null) {
    openConsulValue(project, config, consulKey)
    return
  }
  // A MongoDB collection, a Kafka topic and an Elasticsearch index open in their editors.
  if (preview && node != null && openSourceNode(project, config, node)) return
  // A SQL table or view opens in the data editor.
  if (preview && node != null && config.kind in SQL_KINDS && (node.kind == NodeKind.TABLE || node.kind == NodeKind.VIEW)) {
    TableDataFile.open(project, config.id, config.name, node)
    return
  }
  val sessions = DataSessions.getInstance(project)
  sessions.scope.launch {
    val opened = runCatching { sessions.use(config.id) { it.consoleExtension to node?.let(it::previewQuery) } }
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
