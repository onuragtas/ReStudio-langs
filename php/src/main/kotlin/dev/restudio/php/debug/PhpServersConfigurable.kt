package dev.restudio.php.debug

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.CollectionListModel
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.COLUMNS_SHORT
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.ui.table.TableView
import com.intellij.util.ui.ColumnInfo
import com.intellij.util.ui.ListTableModel
import com.intellij.util.ui.StatusText
import dev.restudio.php.PhpBundle
import java.awt.BorderLayout
import java.awt.CardLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent

/** Settings > ReStudio > PHP > Servers: the hosts that run the code of the project, and their path mappings. */
class PhpServersConfigurable(private val project: Project) : SearchableConfigurable {
  private val servers = CollectionListModel<PhpServer>()
  private val list = JBList(servers)
  private val cards = CardLayout()
  private val detail = JPanel(cards)

  private val name = JBTextField()
  private val shared = JBCheckBox(PhpBundle.message("servers.shared"))
  private val host = JBTextField()
  private val port = JBTextField()
  private val useMappings = JBCheckBox(PhpBundle.message("servers.use.mappings"))
  private val mappings = ListTableModel<PathMapping>(
    column(PhpBundle.message("servers.mapping.local")) { it.local },
    column(PhpBundle.message("servers.mapping.remote")) { it.remote },
  )
  private val table = TableView(mappings)
  private var tablePanel: JPanel? = null

  /** The fields get the values of a server, so their listeners must not write. */
  private var filling = false

  /** A server of a notification. The page shows it, and adds it when it is new. */
  private var proposed: PhpServer? = null

  override fun getId(): String = ID

  override fun getDisplayName(): String = PhpBundle.message("servers.settings.display.name")

  override fun createComponent(): JComponent {
    list.selectionMode = ListSelectionModel.SINGLE_SELECTION
    list.cellRenderer = textListCellRenderer { it.name.ifEmpty { PhpBundle.message("servers.unnamed") } }
    list.emptyText.text = PhpBundle.message("servers.empty")
    list.addListSelectionListener { if (!it.valueIsAdjusting) show(list.selectedValue) }
    val master = ToolbarDecorator.createDecorator(list)
      .setAddAction { add(PhpServer(useMappings = false, mappings = mutableListOf(PathMapping(project.basePath.orEmpty(), "")))) }
      .setRemoveAction { remove() }
      .addExtraAction(object : DumbAwareAction(PhpBundle.message("servers.copy"), null, AllIcons.Actions.Copy) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
          e.presentation.isEnabled = list.selectedValue != null
        }

        override fun actionPerformed(e: AnActionEvent) {
          list.selectedValue?.let { add(it.copyOf().apply { name = PhpBundle.message("servers.copy.name", it.name) }) }
        }
      })
      .disableUpDownActions().createPanel()
    bind()
    detail.add(StatusPanel(PhpBundle.message("servers.empty.detail")), NOTHING)
    detail.add(detailPanel(), SERVER)
    return OnePixelSplitter(false, 0.28f).apply {
      firstComponent = master
      secondComponent = detail
    }
  }

  private fun detailPanel(): JComponent {
    table.setShowGrid(false)
    val tablePanel = ToolbarDecorator.createDecorator(table)
      .setAddAction { edit(PathMapping(project.basePath.orEmpty(), ""))?.let { changeMappings { rows -> rows + it } } }
      .setRemoveAction { table.selectedObjects.toSet().let { gone -> changeMappings { rows -> rows.filter { row -> gone.none { it === row } } } } }
      .setEditAction { editSelected() }
      .disableUpDownActions().createPanel()
    this.tablePanel = tablePanel
    useMappings.addActionListener { tablePanel.isVisible = useMappings.isSelected }
    return panel {
      row(PhpBundle.message("servers.name")) {
        cell(name).align(AlignX.FILL).resizableColumn()
        cell(shared)
      }
      row(PhpBundle.message("servers.host")) {
        cell(host).align(AlignX.FILL).resizableColumn()
        label(PhpBundle.message("servers.port"))
        cell(port).columns(COLUMNS_SHORT / 2)
      }
      row { cell(useMappings).comment(PhpBundle.message("servers.use.mappings.comment")) }
      row { cell(tablePanel).align(Align.FILL) }.resizableRow()
      row { comment(PhpBundle.message("servers.comment"), maxLineLength = 55) }
    }.also { it.border = com.intellij.util.ui.JBUI.Borders.empty(0, 12) }
  }

  private fun bind() {
    fun text(field: JBTextField, write: PhpServer.(String) -> Unit) = field.document.addDocumentListener(object : DocumentAdapter() {
      override fun textChanged(e: DocumentEvent) = change { write(field.text.trim()) }
    })
    text(name) { name = it }
    text(host) { host = it }
    text(port) { port = it.toIntOrNull() ?: 0 }
    shared.addActionListener { change { shared = this@PhpServersConfigurable.shared.isSelected } }
    useMappings.addActionListener { change { useMappings = this@PhpServersConfigurable.useMappings.isSelected } }
    object : com.intellij.ui.DoubleClickListener() {
      override fun onDoubleClick(event: java.awt.event.MouseEvent): Boolean = editSelected()
    }.installOn(table)
  }

  private fun change(write: PhpServer.() -> Unit) {
    val server = list.selectedValue ?: return
    if (filling) return
    server.write()
    servers.contentsChanged(server)
  }

  private fun changeMappings(next: (List<PathMapping>) -> List<PathMapping>) {
    change { mappings = next(mappings).toMutableList() }
    mappings.items = list.selectedValue?.mappings?.toList().orEmpty()
  }

  private fun editSelected(): Boolean {
    val row = table.selectedObject ?: return false
    edit(row)?.let { next -> changeMappings { rows -> rows.map { if (it === row) next else it } } }
    return true
  }

  private fun edit(mapping: PathMapping): PathMapping? = MappingDialog(project, mapping).let { if (it.showAndGet()) it.result else null }

  private fun add(server: PhpServer) {
    servers.add(server)
    list.setSelectedValue(server, true)
    list.selectedIndex = servers.size - 1
    name.requestFocusInWindow()
  }

  private fun remove() {
    val index = list.selectedIndex
    if (index < 0) return
    servers.remove(index)
    list.selectedIndex = index.coerceAtMost(servers.size - 1)
    if (servers.isEmpty) show(null)
  }

  private fun show(server: PhpServer?) {
    cards.show(detail, if (server == null) NOTHING else SERVER)
    if (server == null) return
    filling = true
    try {
      name.text = server.name
      shared.isSelected = server.shared
      host.text = server.host
      port.text = server.port.toString()
      useMappings.isSelected = server.useMappings
      mappings.items = server.mappings.toList()
      tablePanel?.isVisible = server.useMappings
    }
    finally {
      filling = false
    }
  }

  override fun isModified(): Boolean = servers.items != PhpServers.getInstance(project).all

  override fun reset() {
    servers.replaceAll(PhpServers.getInstance(project).all.map { it.copyOf() })
    val wanted = proposed
    when {
      wanted == null -> list.selectedIndex = if (servers.isEmpty) -1 else 0
      servers.items.any { it.name == wanted.name } -> list.selectedIndex = servers.items.indexOfFirst { it.name == wanted.name }
      else -> add(wanted)
    }
    show(list.selectedValue)
  }

  override fun apply() {
    val all = servers.items
    if (all.any { it.name.isBlank() }) throw ConfigurationException(PhpBundle.message("servers.error.name"))
    all.groupBy { it.name }.values.firstOrNull { it.size > 1 }?.let { throw ConfigurationException(PhpBundle.message("servers.error.same.name", it.first().name)) }
    all.firstOrNull { it.port !in 1..65535 }?.let { throw ConfigurationException(PhpBundle.message("servers.error.port", it.name)) }
    PhpServers.getInstance(project).all = all.map { it.copyOf() }
    servers.replaceAll(all.sortedBy { it.name.lowercase() })
    proposed = null
  }

  private class StatusPanel(text: String) : JPanel(BorderLayout()) {
    private val status = object : StatusText(this) {
      override fun isStatusVisible() = true
    }.also { it.text = text }

    override fun paintComponent(g: java.awt.Graphics) {
      super.paintComponent(g)
      status.paint(this, g)
    }
  }

  companion object {
    const val ID: String = "dev.restudio.php.servers"
    private const val NOTHING = "nothing"
    private const val SERVER = "server"

    private fun column(title: String, value: (PathMapping) -> String) = object : ColumnInfo<PathMapping, String>(title) {
      override fun valueOf(item: PathMapping): String = value(item)
    }

    /** Opens the page. It shows [server], and adds it when the project does not have it. */
    fun show(project: Project, server: PhpServer?) {
      ShowSettingsUtil.getInstance().editConfigurable(project, PhpServersConfigurable(project).also { it.proposed = server })
    }
  }
}

/** Edits one row of the path mappings. */
private class MappingDialog(project: Project, private val before: PathMapping) : DialogWrapper(project) {
  private val local = TextFieldWithBrowseButton()
  private val remote = JBTextField(before.remote)

  val result: PathMapping get() = PathMapping(local.text.trim(), clean(remote.text))

  init {
    title = PhpBundle.message("servers.mapping.title")
    local.text = before.local
    local.addBrowseFolderListener(project, FileChooserDescriptorFactory.createSingleFileOrFolderDescriptor())
    init()
  }

  override fun createCenterPanel(): JComponent = panel {
    row(PhpBundle.message("servers.mapping.local") + ":") { cell(local).align(AlignX.FILL).columns(40) }
    row(PhpBundle.message("servers.mapping.remote") + ":") {
      cell(remote).align(AlignX.FILL).comment(PhpBundle.message("servers.mapping.remote.comment"))
    }
  }

  override fun getPreferredFocusedComponent(): JComponent = remote

  override fun doValidate(): ValidationInfo? = when {
    local.text.isBlank() -> ValidationInfo(PhpBundle.message("servers.mapping.error.local"), local.textField)
    !ABSOLUTE.containsMatchIn(remote.text.trim()) -> ValidationInfo(PhpBundle.message("servers.mapping.error.remote"), remote)
    else -> null
  }

  private fun clean(path: String) = path.trim().let { if (it.length > 1) it.trimEnd('/') else it }

  private companion object {
    val ABSOLUTE = Regex("""^(/|[A-Za-z]:[\\/])""")
  }
}
