package dev.restudio.data.schema

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.ui.withShortcut
import dev.restudio.data.ui.DataShortcut
import dev.restudio.data.model.DataSessions
import dev.restudio.data.ui.ConnectionDecor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.beans.PropertyChangeListener
import java.io.IOException
import java.nio.file.Files
import javax.imageio.ImageIO
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The layout and the text exports of an ER diagram. It has no UI, so the tests can call it.
 *
 * The layout puts the tables in layers. A table is one layer to the right of each table that it points to. Each layer
 * is a column of boxes. A large layer wraps into more columns.
 */
object ErModel {
  const val GAP = 60
  const val MAX_PER_COLUMN = 8

  /** The layer of each table: 0 for a table without foreign keys, else one more than the layers it points to. */
  fun layers(tables: List<TableDef>): Map<String, Int> {
    val names = tables.map { it.name }.toSet()
    val result = HashMap<String, Int>()
    val visiting = HashSet<String>()
    fun layer(table: TableDef): Int {
      result[table.name]?.let { return it }
      if (!visiting.add(table.name)) return 0
      val targets = table.foreignKeys.map { it.refTable }.filter { it in names && it != table.name }
      val value = targets.maxOfOrNull { target -> layer(tables.first { it.name == target }) + 1 } ?: 0
      visiting.remove(table.name)
      result[table.name] = value
      return value
    }
    tables.forEach(::layer)
    return result
  }

  /** The box of each table. [size] gives the size of the box of a table. */
  fun layout(tables: List<TableDef>, size: (TableDef) -> Dimension): Map<String, Rectangle> {
    val layers = layers(tables)
    val result = LinkedHashMap<String, Rectangle>()
    var x = GAP / 2
    for ((_, group) in tables.groupBy { layers.getValue(it.name) }.toSortedMap()) {
      for (column in group.sortedBy { it.name.lowercase() }.chunked(MAX_PER_COLUMN)) {
        var y = GAP / 2
        var width = 0
        for (table in column) {
          val box = size(table)
          result[table.name] = Rectangle(x, y, box.width, box.height)
          y += box.height + GAP / 2
          width = maxOf(width, box.width)
        }
        x += width + GAP
      }
    }
    return result
  }

  /** The tables and the references of [tables] in DBML, the text format of dbdiagram.io. */
  fun dbml(tables: List<TableDef>): String = buildString {
    fun name(text: String) = if (Regex("[A-Za-z_][A-Za-z0-9_]*").matches(text)) text else "\"" + text.replace("\"", "\\\"") + "\""
    for (table in tables) {
      append("Table ").append(name(table.name)).append(" {\n")
      for (column in table.columns) {
        append("  ").append(name(column.name)).append(' ').append(name(column.type.replace(" ", "_")))
        val settings = listOfNotNull("pk".takeIf { column.primaryKey }, "not null".takeIf { !column.nullable && !column.primaryKey },
                                     "increment".takeIf { column.autoIncrement }, column.comment?.let { "note: '${it.replace("'", "\\'")}'" })
        if (settings.isNotEmpty()) append(" [").append(settings.joinToString(", ")).append(']')
        append('\n')
      }
      table.comment?.let { append("  Note: '").append(it.replace("'", "\\'")).append("'\n") }
      append("}\n\n")
    }
    for (table in tables) {
      for (key in table.foreignKeys) {
        key.columns.zip(key.refColumns).forEach { (from, to) ->
          append("Ref: ").append(name(table.name)).append('.').append(name(from)).append(" > ").append(name(key.refTable)).append('.').append(name(to)).append('\n')
        }
      }
    }
  }

  /** The diagram as SVG: a box for each table and a line for each foreign key. [lineHeight] is the height of one text line. */
  fun svg(tables: List<TableDef>, boxes: Map<String, Rectangle>, lineHeight: Int): String {
    fun esc(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    val width = (boxes.values.maxOfOrNull { it.x + it.width } ?: 0) + GAP / 2
    val height = (boxes.values.maxOfOrNull { it.y + it.height } ?: 0) + GAP / 2
    return buildString {
      append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"$width\" height=\"$height\" font-family=\"sans-serif\" font-size=\"${lineHeight - 6}\">\n")
      append("<rect width=\"100%\" height=\"100%\" fill=\"white\"/>\n")
      for ((from, to) in lines(tables, boxes, lineHeight)) {
        append("<line x1=\"${from.x}\" y1=\"${from.y}\" x2=\"${to.x}\" y2=\"${to.y}\" stroke=\"#6a7fb0\" stroke-width=\"1.5\"/>\n")
        append("<circle cx=\"${to.x}\" cy=\"${to.y}\" r=\"3\" fill=\"#6a7fb0\"/>\n")
      }
      for (table in tables) {
        val box = boxes[table.name] ?: continue
        append("<rect x=\"${box.x}\" y=\"${box.y}\" width=\"${box.width}\" height=\"${box.height}\" fill=\"#ffffff\" stroke=\"#556\"/>\n")
        append("<rect x=\"${box.x}\" y=\"${box.y}\" width=\"${box.width}\" height=\"$lineHeight\" fill=\"#dde4f4\" stroke=\"#556\"/>\n")
        append("<text x=\"${box.x + 6}\" y=\"${box.y + lineHeight - 6}\" font-weight=\"bold\">${esc(table.name)}</text>\n")
        rows(table).forEachIndexed { i, row ->
          append("<text x=\"${box.x + 6}\" y=\"${box.y + lineHeight * (i + 2) - 6}\">${esc(row)}</text>\n")
        }
      }
      append("</svg>\n")
    }
  }

  /** The text rows of a box: a marker, the column name and its type. A large table shows its first columns only. */
  fun rows(table: TableDef): List<String> {
    val keyColumns = table.foreignKeys.flatMap { it.columns }.toSet()
    val shown = table.columns.take(MAX_ROWS).map { column ->
      val marker = when {
        column.primaryKey -> "PK "
        column.name in keyColumns -> "FK "
        else -> "   "
      }
      "$marker${column.name}  ${column.type}"
    }
    return if (table.columns.size > MAX_ROWS) shown + DataBundle.message("schema.diagram.more", table.columns.size - MAX_ROWS) else shown
  }

  /** The start and the end of each foreign key line: from the key column of the table to the header of the target. */
  fun lines(tables: List<TableDef>, boxes: Map<String, Rectangle>, lineHeight: Int): List<Pair<Point, Point>> = buildList {
    for (table in tables) {
      val box = boxes[table.name] ?: continue
      for (key in table.foreignKeys) {
        val target = boxes[key.refTable] ?: continue
        val row = table.columns.indexOfFirst { it.name == key.columns.firstOrNull() }.coerceIn(0, MAX_ROWS - 1)
        val y = box.y + lineHeight * (row + 1) + lineHeight / 2
        val targetY = target.y + lineHeight / 2
        // The line leaves the side of the box that faces the target. Boxes in the same column join at their left sides.
        add(when {
          target.x >= box.x + box.width -> Point(box.x + box.width, y) to Point(target.x, targetY)
          target.x + target.width <= box.x -> Point(box.x, y) to Point(target.x + target.width, targetY)
          else -> Point(box.x, y) to Point(target.x, targetY)
        })
      }
    }
  }

  const val MAX_ROWS = 30
}

/** The ER diagram of one schema in an editor tab. It is not a file on disk. */
class ErDiagramFile(val connectionId: String, val connectionName: String, val schemaName: String, val schemaPath: Map<String, String>) :
  LightVirtualFile(DataBundle.message("schema.diagram.tab", schemaName), PlainTextFileType.INSTANCE, "") {
  init {
    isWritable = false
  }

  override fun equals(other: Any?) = other is ErDiagramFile && other.connectionId == connectionId && other.schemaPath == schemaPath
  override fun hashCode() = connectionId.hashCode() * 31 + schemaPath.hashCode()

  companion object {
    fun open(project: Project, connectionId: String, connectionName: String, schemaName: String, schemaPath: Map<String, String>) {
      val open = FileEditorManager.getInstance(project).openFiles.filterIsInstance<ErDiagramFile>()
        .firstOrNull { it.connectionId == connectionId && it.schemaPath == schemaPath }
      OpenFileDescriptor(project, open ?: ErDiagramFile(connectionId, connectionName, schemaName, schemaPath)).navigate(true)
    }
  }
}

class ErDiagramEditorProvider : FileEditorProvider, DumbAware {
  override fun accept(project: Project, file: VirtualFile): Boolean = file is ErDiagramFile
  override fun createEditor(project: Project, file: VirtualFile): FileEditor = ErDiagramEditor(project, file as ErDiagramFile)
  override fun getEditorTypeId(): String = "restudio-er-diagram"
  override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/** Draws the tables of a schema and their foreign keys. The user can drag a box, and export the diagram. */
class ErDiagramEditor(private val project: Project, private val file: ErDiagramFile) : UserDataHolderBase(), FileEditor {
  private var tables: List<TableDef> = emptyList()
  private var boxes: MutableMap<String, Rectangle> = LinkedHashMap()
  private val status = JBLabel(DataBundle.message("node.loading"))
  private val canvas = Canvas()
  private val panel = JPanel(BorderLayout())

  init {
    val actions = DefaultActionGroup(
      action("action.refresh", AllIcons.Actions.Refresh) { load() }.withShortcut(DataShortcut.REFRESH, panel),
      action("schema.diagram.export.png", AllIcons.ToolbarDecorator.Export) { export("png") },
      action("schema.diagram.export.svg", AllIcons.FileTypes.Image) { export("svg") },
      action("schema.diagram.export.dbml", AllIcons.FileTypes.Text) { export("dbml") },
    )
    val toolbar = ActionManager.getInstance().createActionToolbar("ReStudioErDiagram", actions, true).also { it.targetComponent = canvas }
    panel.add(JPanel(BorderLayout()).apply {
      add(toolbar.component, BorderLayout.WEST)
      add(status, BorderLayout.CENTER)
    }, BorderLayout.NORTH)
    panel.add(JBScrollPane(canvas), BorderLayout.CENTER)
    load()
  }

  private fun action(key: String, icon: javax.swing.Icon, run: () -> Unit) = object : DumbAwareAction(DataBundle.message(key), null, icon) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun actionPerformed(e: AnActionEvent) = run()
  }

  private fun load() {
    status.text = DataBundle.message("node.loading")
    val sessions = DataSessions.getInstance(project)
    sessions.scope.launch {
      val result = runCatching { sessions.use(file.connectionId) { SchemaReader(it.requireJdbc()).tables(file.schemaPath) } }
      withContext(Dispatchers.EDT) {
        result.onSuccess {
          tables = it
          boxes = ErModel.layout(it) { table -> canvas.boxSize(table) }.toMutableMap()
          status.text = DataBundle.message("schema.diagram.status", it.size, it.sumOf { t -> t.foreignKeys.size })
          canvas.revalidate()
          canvas.repaint()
        }
        result.onFailure { status.text = it.message ?: it.javaClass.simpleName }
      }
    }
  }

  private fun export(extension: String) {
    if (tables.isEmpty()) return
    val descriptor = FileSaverDescriptor(DataBundle.message("schema.diagram.export.title"), "", extension)
    val target = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project).save("${file.schemaName}.$extension") ?: return
    try {
      val path = target.file.toPath()
      when (extension) {
        "png" -> {
          val size = canvas.preferredSize
          val image = BufferedImage(size.width.coerceAtLeast(1), size.height.coerceAtLeast(1), BufferedImage.TYPE_INT_RGB)
          val g = image.createGraphics()
          g.color = Color.WHITE
          g.fillRect(0, 0, image.width, image.height)
          canvas.draw(g, export = true)
          g.dispose()
          ImageIO.write(image, "png", path.toFile())
        }
        "svg" -> Files.writeString(path, ErModel.svg(tables, boxes, canvas.lineHeight()))
        else -> Files.writeString(path, ErModel.dbml(tables))
      }
    }
    catch (e: IOException) {
      Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, DataBundle.message("schema.diagram.export.title"))
    }
  }

  private inner class Canvas : JPanel() {
    private var dragged: String? = null
    private var offset = Point()

    init {
      background = UIUtil.getPanelBackground()
      val mouse = object : MouseAdapter() {
        override fun mousePressed(e: MouseEvent) {
          dragged = boxes.entries.lastOrNull { it.value.contains(e.point) }?.key
          dragged?.let { offset = Point(e.x - boxes.getValue(it).x, e.y - boxes.getValue(it).y) }
        }

        override fun mouseDragged(e: MouseEvent) {
          val name = dragged ?: return
          boxes.getValue(name).location = Point((e.x - offset.x).coerceAtLeast(0), (e.y - offset.y).coerceAtLeast(0))
          revalidate()
          repaint()
        }

        override fun mouseReleased(e: MouseEvent) {
          dragged = null
        }
      }
      addMouseListener(mouse)
      addMouseMotionListener(mouse)
    }

    private val textFont: Font get() = JBUI.Fonts.label()

    fun lineHeight(): Int = getFontMetrics(textFont).height + JBUI.scale(6)

    fun boxSize(table: TableDef): Dimension {
      val metrics = getFontMetrics(textFont.deriveFont(Font.BOLD))
      val width = (listOf(table.name) + ErModel.rows(table)).maxOf { metrics.stringWidth(it) } + JBUI.scale(16)
      return Dimension(width.coerceAtLeast(JBUI.scale(120)), lineHeight() * (ErModel.rows(table).size + 1) + JBUI.scale(4))
    }

    override fun getPreferredSize(): Dimension {
      val width = (boxes.values.maxOfOrNull { it.x + it.width } ?: 0) + ErModel.GAP
      val height = (boxes.values.maxOfOrNull { it.y + it.height } ?: 0) + ErModel.GAP
      return Dimension(width, height)
    }

    override fun paintComponent(g: Graphics) {
      super.paintComponent(g)
      draw(g as Graphics2D, export = false)
    }

    /** Draws the diagram. An [export] uses fixed light colors, because an image has no theme. */
    fun draw(g: Graphics2D, export: Boolean) {
      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
      g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
      val line = lineHeight()
      val lineColor = if (export) Color(0x6a7fb0) else JBColor(Color(0x6a7fb0), Color(0x8fa3d6))
      val boxColor = if (export) Color.WHITE else JBColor(Color.WHITE, Color(0x2b2d30))
      val headerColor = if (export) Color(0xdde4f4) else JBColor(Color(0xdde4f4), Color(0x34405a))
      val borderColor = if (export) Color(0x555566) else JBColor(Color(0x555566), Color(0x8a8d93))
      val textColor = if (export) Color.BLACK else UIUtil.getLabelForeground()
      g.stroke = BasicStroke(1.5f)
      g.color = lineColor
      for ((from, to) in ErModel.lines(tables, boxes, line)) {
        g.drawLine(from.x, from.y, to.x, to.y)
        g.fillOval(to.x - 3, to.y - 3, 6, 6)
      }
      g.stroke = BasicStroke(1f)
      for (table in tables) {
        val box = boxes[table.name] ?: continue
        g.color = boxColor
        g.fillRect(box.x, box.y, box.width, box.height)
        g.color = headerColor
        g.fillRect(box.x, box.y, box.width, line)
        g.color = borderColor
        g.drawRect(box.x, box.y, box.width, box.height)
        g.drawLine(box.x, box.y + line, box.x + box.width, box.y + line)
        g.color = textColor
        g.font = textFont.deriveFont(Font.BOLD)
        val metrics: FontMetrics = g.fontMetrics
        val baseline = (line + metrics.ascent - metrics.descent) / 2
        g.drawString(table.name, box.x + JBUI.scale(8), box.y + baseline)
        g.font = textFont
        ErModel.rows(table).forEachIndexed { i, row -> g.drawString(row, box.x + JBUI.scale(8), box.y + line * (i + 1) + baseline) }
      }
    }
  }

  private val framed by lazy { ConnectionDecor.frame(panel, file.connectionId, this) }

  override fun getComponent(): JComponent = framed
  override fun getPreferredFocusedComponent(): JComponent = canvas
  override fun getName(): String = DataBundle.message("schema.diagram")
  override fun setState(state: FileEditorState) = Unit
  override fun isModified() = false
  override fun isValid() = true
  override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit
  override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit
  override fun getFile(): VirtualFile = file
  override fun dispose() = Unit
}
