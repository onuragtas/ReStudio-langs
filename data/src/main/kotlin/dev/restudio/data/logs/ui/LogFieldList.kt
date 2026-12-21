package dev.restudio.data.logs.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.logs.FieldValues
import dev.restudio.data.logs.LogField
import dev.restudio.data.logs.LogFilter
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.DefaultListModel
import javax.swing.JList
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent

/** What the field list asks of the log view. */
interface LogFieldHost {
  fun isColumn(field: String): Boolean
  fun toggleColumn(field: String)
  fun addFilter(filter: LogFilter)

  /** Adds `field:"value"` to the query text, or its negation, and runs the search. */
  fun addToSearch(field: String, value: String, negate: Boolean)

  /** Loads the most frequent values of [field] in the background and gives them, or the error text, on the EDT. */
  fun loadValues(field: LogField, done: (FieldValues?, String?) -> Unit)
}

/**
 * The fields of the stream, like the field list of Kibana Discover: the columns first, then the other fields. A click
 * on a field shows its most frequent values with buttons to filter for a value or to filter it out. The button at the
 * right end of a row adds or removes the column.
 */
class LogFieldList(private val host: LogFieldHost) : JPanel(BorderLayout()) {
  private val search = SearchTextField(false).apply { textEditor.emptyText.text = DataBundle.message("logs.fields.search") }
  private val listModel = DefaultListModel<Any>()
  val list = JBList(listModel).apply {
    selectionMode = ListSelectionModel.SINGLE_SELECTION
    cellRenderer = Renderer()
    getAccessibleContext().accessibleName = DataBundle.message("logs.fields.name")
  }
  private var fields: List<LogField> = emptyList()
  private var popup: JBPopup? = null

  init {
    border = JBUI.Borders.empty()
    add(search, BorderLayout.NORTH)
    add(JBScrollPane(list).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
    search.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
      override fun textChanged(e: DocumentEvent) = refill()
    })
    list.addMouseListener(object : MouseAdapter() {
      override fun mouseClicked(e: MouseEvent) {
        val index = list.locationToIndex(e.point).takeIf { it >= 0 && list.getCellBounds(it, it).contains(e.point) } ?: return
        val field = listModel[index] as? LogField ?: return
        if (e.button != MouseEvent.BUTTON1 || e.isPopupTrigger) return
        val bounds = list.getCellBounds(index, index)
        if (e.x > bounds.x + bounds.width - JBUI.scale(TOGGLE_WIDTH)) host.toggleColumn(field.name) else showValues(field, RelativePoint(list, java.awt.Point(bounds.x + bounds.width, bounds.y)))
      }

      override fun mousePressed(e: MouseEvent) = popupMenu(e)
      override fun mouseReleased(e: MouseEvent) = popupMenu(e)

      private fun popupMenu(e: MouseEvent) {
        if (!e.isPopupTrigger) return
        val index = list.locationToIndex(e.point).takeIf { it >= 0 } ?: return
        (listModel[index] as? LogField)?.let { menu(it, e) }
      }
    })
    list.addKeyListener(object : KeyAdapter() {
      override fun keyPressed(e: KeyEvent) {
        val field = list.selectedValue as? LogField ?: return
        val index = list.selectedIndex
        val bounds = list.getCellBounds(index, index) ?: return
        when (e.keyCode) {
          KeyEvent.VK_ENTER -> showValues(field, RelativePoint(list, java.awt.Point(bounds.x + bounds.width, bounds.y)))
          KeyEvent.VK_SPACE -> host.toggleColumn(field.name)
          else -> return
        }
        e.consume()
      }
    })
  }

  fun setFields(fields: List<LogField>) {
    this.fields = fields
    refill()
  }

  /** Shows the columns again after a change of the columns. */
  fun refill() {
    val filter = search.text.trim().lowercase()
    // Like Kibana, the list hides the keyword sub-field of a text field. The aggregations use it in the background.
    val names = fields.map { it.name }.toSet()
    val shown = fields.filter { field -> (filter.isEmpty() || filter in field.name.lowercase()) && !isSubField(field.name, names) }
    val (selected, other) = shown.partition { host.isColumn(it.name) }
    val selectedValue = (list.selectedValue as? LogField)?.name
    listModel.clear()
    if (selected.isNotEmpty()) {
      listModel.addElement(Header(DataBundle.message("logs.fields.selected")))
      selected.forEach(listModel::addElement)
    }
    listModel.addElement(Header(DataBundle.message("logs.fields.available", other.size)))
    other.forEach(listModel::addElement)
    selectedValue?.let { name -> (0 until listModel.size).firstOrNull { (listModel[it] as? LogField)?.name == name }?.let(list::setSelectedIndex) }
  }

  private fun menu(field: LogField, e: MouseEvent) {
    val menu = JPopupMenu()
    menu.add(JMenuItem(DataBundle.message(if (host.isColumn(field.name)) "logs.column.remove" else "logs.column.add")).apply { addActionListener { host.toggleColumn(field.name) } })
    menu.add(JMenuItem(DataBundle.message("logs.fields.values")).apply { addActionListener { showValues(field, RelativePoint(e)) } })
    menu.addSeparator()
    menu.add(JMenuItem(DataBundle.message("logs.filter.exists")).apply { addActionListener { host.addFilter(LogFilter(field.name, null)) } })
    menu.add(JMenuItem(DataBundle.message("logs.filter.missing")).apply { addActionListener { host.addFilter(LogFilter(field.name, null, negate = true)) } })
    menu.addSeparator()
    menu.add(JMenuItem(DataBundle.message("logs.copy.name")).apply { addActionListener { CopyPasteManager.getInstance().setContents(StringSelection(field.name)) } })
    menu.show(e.component, e.x, e.y)
  }

  /** The popup of the most frequent values of [field]. */
  fun showValues(field: LogField, at: RelativePoint) {
    popup?.cancel()
    val panel = JPanel(BorderLayout()).apply { border = JBUI.Borders.empty(8) }
    val title = JBLabel(field.name).apply { font = JBUI.Fonts.label().asBold() }
    val actions = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
      add(ActionLink(DataBundle.message(if (host.isColumn(field.name)) "logs.column.remove" else "logs.column.add")) { popup?.cancel(); host.toggleColumn(field.name) })
      add(ActionLink(DataBundle.message("logs.filter.exists")) { popup?.cancel(); host.addFilter(LogFilter(field.name, null)) })
    }
    val body = JPanel(GridBagLayout())
    body.add(JBLabel(DataBundle.message("logs.fields.loading")).apply { foreground = UIUtil.getContextHelpForeground() })
    panel.add(JPanel(BorderLayout()).apply { add(title, BorderLayout.NORTH); add(actions, BorderLayout.SOUTH) }, BorderLayout.NORTH)
    panel.add(body, BorderLayout.CENTER)
    popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, null).setRequestFocus(true).setCancelOnClickOutside(true)
      .setMovable(true).setResizable(true).setTitle(DataBundle.message("logs.fields.values.title")).createPopup().also { it.show(at) }
    host.loadValues(field) { values, error ->
      body.removeAll()
      when {
        error != null -> body.add(JBLabel(error).apply { foreground = JBColor.RED })
        values == null || values.values.isEmpty() -> body.add(JBLabel(DataBundle.message("logs.fields.novalues")))
        else -> fillValues(body, field, values)
      }
      body.revalidate()
      popup?.pack(true, true)
    }
  }

  private fun fillValues(body: JPanel, field: LogField, values: FieldValues) {
    val total = values.total.coerceAtLeast(1)
    val constraints = GridBagConstraints().apply { insets = JBUI.insets(2); anchor = GridBagConstraints.WEST }
    values.values.forEachIndexed { row, (value, count) ->
      constraints.gridy = row
      constraints.gridx = 0
      constraints.weightx = 1.0
      constraints.fill = GridBagConstraints.HORIZONTAL
      body.add(ValueBar(value.ifEmpty { "\"\"" }, count.toDouble() / total, count), constraints)
      constraints.weightx = 0.0
      constraints.fill = GridBagConstraints.NONE
      constraints.gridx = 1
      body.add(com.intellij.ui.InplaceButton(DataBundle.message("logs.filter.for"), AllIcons.General.Add) { popup?.cancel(); host.addFilter(LogFilter(field.name, value)) }, constraints)
      constraints.gridx = 2
      body.add(com.intellij.ui.InplaceButton(DataBundle.message("logs.filter.out"), AllIcons.General.Remove) { popup?.cancel(); host.addFilter(LogFilter(field.name, value, negate = true)) }, constraints)
      body.add(com.intellij.ui.InplaceButton(DataBundle.message("logs.search.add"), AllIcons.Actions.Find) { popup?.cancel(); host.addToSearch(field.name, value, false) }, constraints)
    }
    constraints.gridy = values.values.size
    constraints.gridx = 0
    constraints.gridwidth = 3
    body.add(JBLabel(DataBundle.message("logs.fields.total", values.total, values.other)).apply { foreground = UIUtil.getContextHelpForeground() }, constraints)
  }

  /** One value with a bar of its share. */
  private class ValueBar(private val value: String, private val share: Double, count: Long) : JBLabel() {
    init {
      text = "<html>${escape(value.take(80))} <font color='#888888'>${"%.1f".format(share * 100)}% · $count</font></html>"
      border = JBUI.Borders.empty(2, 4, 6, 4)
      preferredSize = Dimension(JBUI.scale(300), preferredSize.height)
      toolTipText = value.take(2000)
    }

    override fun paintComponent(g: Graphics) {
      g.color = BAR_BACK
      g.fillRect(JBUI.scale(4), height - JBUI.scale(4), width - JBUI.scale(8), JBUI.scale(3))
      g.color = BAR
      g.fillRect(JBUI.scale(4), height - JBUI.scale(4), ((width - JBUI.scale(8)) * share).toInt(), JBUI.scale(3))
      super.paintComponent(g)
    }

    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
  }

  private data class Header(val text: String)

  private inner class Renderer : ColoredListCellRenderer<Any>() {
    override fun customizeCellRenderer(list: JList<out Any>, value: Any?, index: Int, selected: Boolean, hasFocus: Boolean) {
      when (value) {
        is Header -> {
          append(value.text, SimpleTextAttributes.GRAYED_BOLD_ATTRIBUTES)
          border = JBUI.Borders.empty(6, 4, 2, 4)
        }
        is LogField -> {
          border = JBUI.Borders.empty(1, 8, 1, 4)
          append(typeBadge(value.type) + "  ", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
          append(value.name)
          icon = null
          val column = host.isColumn(value.name)
          toolTipText = DataBundle.message(if (column) "logs.column.remove" else "logs.column.add")
          append("", SimpleTextAttributes.REGULAR_ATTRIBUTES)
          setIconOnTheRight(true)
          icon = if (column) AllIcons.General.Remove else AllIcons.General.Add
        }
      }
    }
  }

  companion object {
    private const val TOGGLE_WIDTH = 24

    fun isSubField(name: String, names: Set<String>): Boolean =
      (name.endsWith(".keyword") || name.endsWith(".raw")) && name.substringBeforeLast('.') in names
    private val BAR = JBColor(0x3574F0, 0x548AF7)
    private val BAR_BACK = JBColor(0xE4E6EB, 0x393B40)

    /** A short sign of the field type: `t` for text, `#` for a number, `@` for a time. */
    fun typeBadge(type: String): String = when (type.lowercase()) {
      "text", "string", "keyword", "match_only_text", "wildcard", "constant_keyword" -> "t"
      "long", "integer", "short", "byte", "double", "float", "half_float", "scaled_float", "unsigned_long", "numeric", "int" -> "#"
      "date", "date_nanos" -> "@"
      "boolean" -> "b"
      "ip" -> "ip"
      "geo_point", "geo_shape" -> "⌖"
      else -> "?"
    }
  }
}
