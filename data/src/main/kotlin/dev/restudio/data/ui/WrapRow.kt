package dev.restudio.data.ui

import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * Shows two components in one row: [first] on the left and [second] on the right. When the width is too small for both,
 * [second] goes below [first], and each of them gets the whole width.
 *
 * Without a [share], [second] has its preferred width. With a [share], [first] gets this part of the width, and the row
 * wraps below [wrapBelow] pixels.
 */
internal class WrapRow(
  private val first: JComponent,
  private val second: JComponent,
  private val share: Double? = null,
  private val wrapBelow: Int = 0,
) : JPanel(null) {
  private var wrapped = false

  init {
    add(first)
    add(second)
  }

  private fun wraps(): Boolean = width > 0 && width < if (share == null) first.preferredSize.width + second.preferredSize.width else wrapBelow

  override fun getPreferredSize(): Dimension {
    val a = first.preferredSize
    val b = second.preferredSize
    return Dimension(a.width + b.width, if (wraps()) a.height + b.height else maxOf(a.height, b.height))
  }

  override fun getMinimumSize(): Dimension = Dimension(0, preferredSize.height)

  override fun doLayout() {
    val wraps = wraps()
    if (wraps) {
      val top = first.preferredSize.height
      first.setBounds(0, 0, width, top)
      second.setBounds(0, top, width, second.preferredSize.height)
    }
    else {
      val right = if (share == null) second.preferredSize.width else (width * (1 - share)).toInt()
      first.setBounds(0, 0, width - right, height)
      second.setBounds(width - right, 0, right, height)
    }
    if (wraps != wrapped) {
      wrapped = wraps
      // The parent used the height of the old width, so it must lay out again.
      SwingUtilities.invokeLater(::revalidate)
    }
  }

  companion object {
    /**
     * A [label] and a [field] without a box, for a thin row like the WHERE and ORDER BY row of DataGrip. With
     * [separator], a line separates it from the part on its left.
     */
    fun compact(label: JBLabel, field: javax.swing.JTextField, separator: Boolean = false): JPanel = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
      border = if (separator) JBUI.Borders.compound(JBUI.Borders.customLineLeft(JBUI.CurrentTheme.ToolWindow.borderColor()), JBUI.Borders.empty(0, 8))
               else JBUI.Borders.empty(0, 8)
      label.foreground = com.intellij.ui.JBColor.GRAY
      field.border = JBUI.Borders.empty(3, 0)
      field.isOpaque = false
      add(label, BorderLayout.WEST)
      add(field, BorderLayout.CENTER)
    }

    /** The page controls of an editor: [before], the [search] field that shrinks in a narrow editor, and [after]. */
    fun paging(search: JComponent, before: List<JComponent>, after: List<JComponent>): JPanel {
      fun group(parts: List<JComponent>) = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply { parts.forEach(::add) }
      search.minimumSize = Dimension(0, search.preferredSize.height)
      return JPanel(BorderLayout()).apply {
        if (before.isNotEmpty()) add(group(before), BorderLayout.WEST)
        add(search, BorderLayout.CENTER)
        add(group(after), BorderLayout.EAST)
      }
    }
  }
}
