package dev.restudio.data.ui

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Dimension
import java.awt.Graphics
import javax.swing.JComponent
import javax.swing.JTable
import javax.swing.event.TableModelListener

/**
 * The row numbers on the left of a result table, like DataGrip. Put it into the row header of the scroll pane of
 * [table]. The first row shows [first] plus one, so the numbers continue on the next page of the data editor.
 */
class RowNumbers(private val table: JTable, private val first: () -> Long) : JComponent() {
  private val listener = TableModelListener {
    revalidate()
    repaint()
  }

  init {
    table.model.addTableModelListener(listener)
    table.addPropertyChangeListener("model") { event ->
      (event.oldValue as? javax.swing.table.TableModel)?.removeTableModelListener(listener)
      (event.newValue as? javax.swing.table.TableModel)?.addTableModelListener(listener)
    }
    font = table.font
  }

  override fun getPreferredSize(): Dimension {
    val last = (first() + table.rowCount).coerceAtLeast(1)
    val width = getFontMetrics(table.font).stringWidth(last.toString()) + JBUI.scale(PADDING * 2)
    return Dimension(width.coerceAtLeast(JBUI.scale(MIN_WIDTH)), table.preferredSize.height)
  }

  override fun paintComponent(g: Graphics) {
    val clip = g.clipBounds ?: return
    g.color = UIUtil.getPanelBackground()
    g.fillRect(clip.x, clip.y, clip.width, clip.height)
    if (table.rowCount == 0) return
    com.intellij.util.ui.GraphicsUtil.setupAntialiasing(g)
    g.font = table.font
    g.color = JBColor.GRAY
    val metrics = g.fontMetrics
    val start = table.rowAtPoint(java.awt.Point(0, clip.y)).coerceAtLeast(0)
    val end = table.rowAtPoint(java.awt.Point(0, clip.y + clip.height)).let { if (it < 0) table.rowCount - 1 else it }
    val base = first()
    for (row in start..end) {
      val rect = table.getCellRect(row, 0, true)
      val text = (base + row + 1).toString()
      val x = width - JBUI.scale(PADDING) - metrics.stringWidth(text)
      val y = rect.y + (rect.height - metrics.height) / 2 + metrics.ascent
      g.drawString(text, x, y)
    }
  }

  private companion object {
    const val PADDING = 6
    const val MIN_WIDTH = 24
  }
}
