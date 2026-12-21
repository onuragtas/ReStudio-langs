package dev.restudio.data.logs.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import dev.restudio.data.DataBundle
import dev.restudio.data.logs.LogFilter
import java.awt.Cursor
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu

/**
 * The filters of the search as pills, like the filter bar of Kibana. A click on a pill opens its menu: turn it off or
 * on, invert it, change it or remove it. [onChange] gets the new list after each change.
 */
class LogFilterBar(private val project: Project, private val fields: () -> List<String>, private val onChange: (List<LogFilter>) -> Unit) :
  JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2))) {
  var filters: List<LogFilter> = emptyList()
    private set

  init {
    border = JBUI.Borders.empty(0, 4)
    rebuild()
  }

  fun setFilters(filters: List<LogFilter>, notify: Boolean = false) {
    this.filters = filters
    rebuild()
    if (notify) onChange(filters)
  }

  /** Adds [filter]. The same field and value with the other sign replaces the old filter. */
  fun add(filter: LogFilter) {
    val kept = filters.filterNot { it.field == filter.field && it.value == filter.value }
    setFilters(kept + filter, notify = true)
  }

  private fun change(old: LogFilter, new: LogFilter?) {
    setFilters(filters.mapNotNull { if (it === old) new else it }, notify = true)
  }

  private fun rebuild() {
    removeAll()
    filters.forEach { add(Pill(it)) }
    add(ActionLink(DataBundle.message("logs.filter.add")) {
      val dialog = FilterDialog(project, fields(), null)
      if (dialog.showAndGet()) add(dialog.filter())
    }.apply { setIcon(AllIcons.General.Add, false) })
    if (filters.size > 1) {
      add(ActionLink(DataBundle.message("logs.filter.clear")) { setFilters(emptyList(), notify = true) })
    }
    revalidate()
    repaint()
  }

  /** The text of a filter, for example `NOT service: payments` or `trace.id exists`. */
  fun text(filter: LogFilter): String {
    val body = if (filter.value == null) DataBundle.message("logs.filter.exists.text", filter.field) else "${filter.field}: ${filter.value}"
    return if (filter.negate) "NOT $body" else body
  }

  private inner class Pill(private val filter: LogFilter) : JBLabel(text(filter)) {
    init {
      border = JBUI.Borders.empty(2, 8)
      isFocusable = true
      cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
      foreground = if (filter.enabled) UIUtil.getLabelForeground() else UIUtil.getContextHelpForeground()
      toolTipText = DataBundle.message("logs.filter.tooltip")
      getAccessibleContext().accessibleName = DataBundle.message("logs.filter.pill", text(filter))
      addMouseListener(object : MouseAdapter() {
        override fun mouseClicked(e: MouseEvent) = menu(this@Pill, 0, height)
      })
      addKeyListener(object : KeyAdapter() {
        override fun keyPressed(e: KeyEvent) {
          when (e.keyCode) {
            KeyEvent.VK_ENTER, KeyEvent.VK_SPACE -> menu(this@Pill, 0, height)
            KeyEvent.VK_DELETE, KeyEvent.VK_BACK_SPACE -> change(filter, null)
            else -> return
          }
          e.consume()
        }
      })
    }

    override fun paintComponent(g: Graphics) {
      val g2 = g.create() as Graphics2D
      try {
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = when {
          !filter.enabled -> DISABLED
          filter.negate -> NEGATE
          else -> PILL
        }
        g2.fillRoundRect(0, 0, width - 1, height - 1, height, height)
        if (isFocusOwner) {
          g2.color = JBUI.CurrentTheme.Focus.focusColor()
          g2.drawRoundRect(0, 0, width - 1, height - 1, height, height)
        }
      }
      finally {
        g2.dispose()
      }
      super.paintComponent(g)
    }

    private fun menu(component: JComponent, x: Int, y: Int) {
      val menu = JPopupMenu()
      menu.add(JMenuItem(DataBundle.message("logs.filter.edit")).apply {
        addActionListener {
          val dialog = FilterDialog(project, fields(), filter)
          if (dialog.showAndGet()) change(filter, dialog.filter())
        }
      })
      menu.add(JMenuItem(DataBundle.message(if (filter.negate) "logs.filter.include" else "logs.filter.exclude")).apply {
        addActionListener { change(filter, filter.copy(negate = !filter.negate)) }
      })
      menu.add(JMenuItem(DataBundle.message(if (filter.enabled) "logs.filter.disable" else "logs.filter.enable")).apply {
        addActionListener { change(filter, filter.copy(enabled = !filter.enabled)) }
      })
      menu.addSeparator()
      menu.add(JMenuItem(DataBundle.message("logs.filter.remove")).apply { addActionListener { change(filter, null) } })
      menu.show(component, x, y)
    }
  }

  /** The dialog of one filter: the field, the operator and the value. */
  class FilterDialog(project: Project, fields: List<String>, old: LogFilter?) : DialogWrapper(project) {
    private val field = ComboBox(fields.toTypedArray()).apply {
      isEditable = true
      selectedItem = old?.field ?: fields.firstOrNull()
    }
    private val operator = ComboBox(Operator.entries.toTypedArray()).apply {
      selectedItem = when {
        old == null -> Operator.IS
        old.value == null -> if (old.negate) Operator.MISSING else Operator.EXISTS
        old.negate -> Operator.IS_NOT
        else -> Operator.IS
      }
      addActionListener { value.isEnabled = (selectedItem as Operator).hasValue }
    }
    private val value = JBTextField(old?.value.orEmpty(), 30)
    private val enabled = old?.enabled ?: true

    init {
      title = DataBundle.message(if (old == null) "logs.filter.add.title" else "logs.filter.edit")
      value.isEnabled = (operator.selectedItem as Operator).hasValue
      init()
    }

    override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
      .addLabeledComponent(DataBundle.message("logs.filter.field"), field)
      .addLabeledComponent(DataBundle.message("logs.filter.operator"), operator)
      .addLabeledComponent(DataBundle.message("logs.filter.value"), value)
      .panel.apply { preferredSize = JBUI.size(420, preferredSize.height / JBUI.scale(1)) }

    override fun getPreferredFocusedComponent(): JComponent = value

    override fun doValidate(): ValidationInfo? = when {
      (field.selectedItem as? String).isNullOrBlank() -> ValidationInfo(DataBundle.message("logs.filter.field.empty"), field)
      else -> null
    }

    fun filter(): LogFilter {
      val op = operator.selectedItem as Operator
      return LogFilter((field.selectedItem as String).trim(), if (op.hasValue) value.text else null, op.negate, enabled)
    }

    enum class Operator(val key: String, val hasValue: Boolean, val negate: Boolean) {
      IS("logs.filter.op.is", true, false),
      IS_NOT("logs.filter.op.isnot", true, true),
      EXISTS("logs.filter.op.exists", false, false),
      MISSING("logs.filter.op.missing", false, true);

      override fun toString() = DataBundle.message(key)
    }
  }

  companion object {
    private val PILL = JBColor(0xDFE8FB, 0x2E436E)
    private val NEGATE = JBColor(0xFBE0E0, 0x5C2D2D)
    private val DISABLED = JBColor(0xEBECF0, 0x393B40)
  }
}
