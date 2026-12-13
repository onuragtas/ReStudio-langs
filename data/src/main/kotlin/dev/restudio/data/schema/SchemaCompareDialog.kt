package dev.restudio.data.schema

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.CollectionListModel
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataSessions
import dev.restudio.data.ui.DataConsoleEditor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Compares the tables of a source schema with a target schema of the same or another SQL connection. It lists the
 * differences and writes the script that makes the target equal to the source. The script opens in a console of the
 * target, where the user reads it and runs it.
 */
class SchemaCompareDialog(private val project: Project, private val source: ConnectionConfig, private val sourcePath: Map<String, String>) :
  DialogWrapper(project) {
  private val sessions = DataSessions.getInstance(project)
  private val connections = DataConnections.getInstance().all.filter { it.sqlDialect != null }
  private val targetConnection = ComboBox(connections.toTypedArray()).apply {
    renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: ConnectionConfig -> it.name }
    selectedItem = connections.firstOrNull { it.id == source.id }
  }
  private val targetSchema = ComboBox<DataNode>().apply { renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: DataNode -> it.name } }
  private val dropExtra = JBCheckBox(DataBundle.message("schema.compare.drop.extra"))
  private val compareButton = JButton(DataBundle.message("schema.compare.run"))
  private val status = JBLabel(" ")
  private val differences = CollectionListModel<String>()
  private val script = JBTextArea().apply {
    isEditable = false
    font = JBUI.Fonts.create(java.awt.Font.MONOSPACED, font.size)
  }
  private var lastSource: List<TableDef> = emptyList()
  private var lastTarget: List<TableDef> = emptyList()
  private var lastSchema: String? = null

  init {
    title = DataBundle.message("schema.compare.title", source.name, sourceName())
    setOKButtonText(DataBundle.message("schema.compare.open"))
    isOKActionEnabled = false
    targetConnection.addActionListener { loadSchemas() }
    compareButton.addActionListener { compare() }
    dropExtra.addActionListener { updateScript() }
    init()
    loadSchemas()
  }

  private fun sourceName(): String = sourcePath[dev.restudio.data.jdbc.JdbcSession.SCHEMA] ?: sourcePath[dev.restudio.data.jdbc.JdbcSession.CATALOG] ?: source.name

  override fun createCenterPanel(): JComponent {
    val top = JPanel(GridBagLayout())
    val c = GridBagConstraints().apply { anchor = GridBagConstraints.WEST; insets = JBUI.insets(2) }
    c.gridx = 0; c.gridy = 0; top.add(JBLabel(DataBundle.message("schema.compare.source")), c)
    c.gridx = 1; top.add(JBLabel("${source.name} / ${sourceName()}"), c)
    c.gridx = 0; c.gridy = 1; top.add(JBLabel(DataBundle.message("schema.compare.target")), c)
    c.gridx = 1; top.add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
      add(targetConnection)
      add(targetSchema)
      add(compareButton)
    }, c)
    c.gridx = 1; c.gridy = 2; top.add(dropExtra, c)
    c.gridy = 3; top.add(status, c)
    val splitter = JBSplitter(true, 0.45f)
    splitter.firstComponent = JBScrollPane(JBList(differences))
    splitter.secondComponent = JBScrollPane(script)
    return JPanel(BorderLayout(0, JBUI.scale(6))).apply {
      add(top, BorderLayout.NORTH)
      add(splitter, BorderLayout.CENTER)
      preferredSize = Dimension(JBUI.scale(820), JBUI.scale(600))
    }
  }

  /** Reads the schemas of the target connection from its tree. SQLite has one schema without a name. */
  private fun loadSchemas() {
    val config = targetConnection.selectedItem as? ConnectionConfig ?: return
    targetSchema.removeAllItems()
    compareButton.isEnabled = false
    sessions.scope.launch {
      val result = runCatching {
        sessions.use(config.id) { session ->
          if (config.sqlDialect == dev.restudio.data.jdbc.JdbcDialect.SQLITE) listOf(DataNode(NodeKind.SCHEMA, "main"))
          else session.children(null).filter { it.kind == NodeKind.SCHEMA || it.kind == NodeKind.DATABASE }
        }
      }
      withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
        result.onSuccess { nodes ->
          nodes.forEach(targetSchema::addItem)
          val same = nodes.firstOrNull { it.name == sourceName() && config.id != source.id }
          // The same connection suggests another schema; another connection suggests the schema of the same name.
          targetSchema.selectedItem = same ?: nodes.firstOrNull { config.id != source.id || it.name != sourceName() } ?: nodes.firstOrNull()
          compareButton.isEnabled = nodes.isNotEmpty()
          status.text = " "
        }
        result.onFailure { status.text = it.message ?: it.javaClass.simpleName }
      }
    }
  }

  private fun compare() {
    val config = targetConnection.selectedItem as? ConnectionConfig ?: return
    val schemaNode = targetSchema.selectedItem as? DataNode ?: return
    val targetPath = schemaNode.path
    status.text = DataBundle.message("node.loading")
    compareButton.isEnabled = false
    sessions.scope.launch {
      val result = runCatching {
        val sourceTables = sessions.use(source.id) { SchemaReader(it.requireJdbc()).tables(sourcePath) }
        val (targetTables, schema) = sessions.use(config.id) { session ->
          val reader = SchemaReader(session.requireJdbc())
          reader.tables(targetPath) to reader.qualifier(targetPath)
        }
        Triple(sourceTables, targetTables, schema)
      }
      withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
        compareButton.isEnabled = true
        result.onSuccess { (sourceTables, targetTables, schema) ->
          lastSource = sourceTables
          lastTarget = targetTables
          lastSchema = schema
          val found = SchemaDiff.compare(sourceTables, targetTables)
          differences.replaceAll(found.map { it.text() })
          status.text = DataBundle.message("schema.compare.status", sourceTables.size, targetTables.size, found.size)
          updateScript()
        }
        result.onFailure { status.text = it.message ?: it.javaClass.simpleName }
      }
    }
  }

  private fun updateScript() {
    val config = targetConnection.selectedItem as? ConnectionConfig ?: return
    val dialect = config.sqlDialect ?: return
    if (lastSource.isEmpty() && lastTarget.isEmpty()) return
    val text = SchemaDiff.migration(lastSource, lastTarget, DdlGenerator(dialect), lastSchema, dropExtra.isSelected).text()
    script.text = text.ifBlank { DataBundle.message("schema.compare.equal") }
    script.caretPosition = 0
    isOKActionEnabled = text.isNotBlank()
  }

  override fun doOKAction() {
    val config = targetConnection.selectedItem as? ConnectionConfig
    val text = script.text
    super.doOKAction()
    if (config == null || text.isBlank()) return
    val file = DataConsoleEditor.openNew(project, config.id, config.name, "sql")
    DataConsoleEditor.appendText(project, file, text)
  }
}
