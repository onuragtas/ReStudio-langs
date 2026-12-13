package dev.restudio.data.grid

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.DataBundle
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Arc2D
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * A chart of the shown rows: a bar, line or pie chart of one number column, with the labels of another column.
 * It shows at most [MAX_POINTS] rows.
 */
class ChartDialog(project: Project, private val columns: List<String>, private val rows: List<List<String?>>) : DialogWrapper(project) {
  enum class Kind(val key: String) { BAR("grid.chart.bar"), LINE("grid.chart.line"), PIE("grid.chart.pie") }

  /** The label and the value of each point. A row with a value that is not a number is not a point. */
  data class Point(val label: String, val value: Double)

  private val labelBox = ComboBox(columns.toTypedArray())
  private val valueBox = ComboBox(columns.toTypedArray())
  private val kindBox = ComboBox(Kind.entries.toTypedArray()).apply {
    renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer("") { it: Kind -> DataBundle.message(it.key) }
  }
  private val canvas = Canvas()

  init {
    title = DataBundle.message("grid.chart.title")
    isModal = false
    // The first column that has numbers is the value, and the first other column is the label.
    val numeric = columns.indices.firstOrNull { c -> rows.any { it[c]?.toDoubleOrNull() != null } } ?: 0
    valueBox.selectedIndex = numeric
    labelBox.selectedIndex = columns.indices.firstOrNull { it != numeric } ?: 0
    listOf(labelBox, valueBox, kindBox).forEach { it.addActionListener { canvas.repaint() } }
    init()
  }

  override fun createCenterPanel(): JComponent = JPanel(BorderLayout()).apply {
    add(JPanel(FlowLayout(FlowLayout.LEFT)).apply {
      add(JBLabel(DataBundle.message("grid.chart.label")))
      add(labelBox)
      add(JBLabel(DataBundle.message("grid.chart.value")))
      add(valueBox)
      add(kindBox)
    }, BorderLayout.NORTH)
    add(canvas.apply { preferredSize = JBUI.size(720, 420) }, BorderLayout.CENTER)
  }

  override fun createActions() = arrayOf(okAction)

  val points: List<Point>
    get() = points(rows, labelBox.selectedIndex, valueBox.selectedIndex)

  private inner class Canvas : JComponent() {
    override fun paintComponent(g: Graphics) {
      val g2 = g.create() as Graphics2D
      try {
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = UIUtil.getPanelBackground()
        g2.fillRect(0, 0, width, height)
        val data = points
        if (data.isEmpty()) {
          g2.color = JBColor.GRAY
          g2.drawString(DataBundle.message("grid.chart.empty"), JBUI.scale(16), JBUI.scale(24))
          return
        }
        when (kindBox.selectedItem as Kind) {
          Kind.BAR, Kind.LINE -> axes(g2, data, kindBox.selectedItem == Kind.LINE)
          Kind.PIE -> pie(g2, data)
        }
      }
      finally {
        g2.dispose()
      }
    }

    private fun axes(g: Graphics2D, data: List<Point>, line: Boolean) {
      val left = JBUI.scale(60)
      val bottom = height - JBUI.scale(40)
      val top = JBUI.scale(16)
      val right = width - JBUI.scale(16)
      val max = maxOf(data.maxOf { it.value }, 0.0)
      val min = minOf(data.minOf { it.value }, 0.0)
      val span = (max - min).takeIf { it > 0 } ?: 1.0
      fun y(v: Double) = bottom - ((v - min) / span * (bottom - top)).toInt()
      g.color = JBColor.GRAY
      g.drawLine(left, y(0.0), right, y(0.0))
      g.drawLine(left, top, left, bottom)
      g.drawString(format(max), JBUI.scale(4), top + JBUI.scale(4))
      g.drawString(format(min), JBUI.scale(4), bottom)
      val step = (right - left).toDouble() / data.size
      var previous: Pair<Int, Int>? = null
      // A label shows only when it has space: each shown label is as far from the next one as the widest label.
      val labelWidth = data.maxOf { g.fontMetrics.stringWidth(it.label.take(12)) } + JBUI.scale(8)
      val every = maxOf(1, kotlin.math.ceil(labelWidth / step).toInt())
      data.forEachIndexed { i, point ->
        val x = left + (i * step).toInt()
        val w = maxOf(1, (step * 0.8).toInt())
        g.color = COLORS[0]
        if (line) {
          val p = x + w / 2 to y(point.value)
          g.stroke = BasicStroke(JBUI.scale(2).toFloat())
          previous?.let { g.drawLine(it.first, it.second, p.first, p.second) }
          g.fillOval(p.first - JBUI.scale(3), p.second - JBUI.scale(3), JBUI.scale(6), JBUI.scale(6))
          previous = p
        }
        else {
          val y0 = y(0.0)
          val y1 = y(point.value)
          g.fillRect(x, minOf(y0, y1), w, maxOf(1, kotlin.math.abs(y1 - y0)))
        }
        if (i % every == 0) {
          g.color = UIUtil.getLabelForeground()
          g.drawString(point.label.take(12), x, bottom + JBUI.scale(16))
        }
      }
    }

    private fun pie(g: Graphics2D, data: List<Point>) {
      val positive = data.filter { it.value > 0 }
      val total = positive.sumOf { it.value }.takeIf { it > 0 } ?: return
      val size = minOf(width, height) - JBUI.scale(40)
      val x = JBUI.scale(20)
      val y = JBUI.scale(20)
      var start = 90.0
      positive.forEachIndexed { i, point ->
        val extent = -point.value / total * 360
        g.color = COLORS[i % COLORS.size]
        g.fill(Arc2D.Double(x.toDouble(), y.toDouble(), size.toDouble(), size.toDouble(), start, extent, Arc2D.PIE))
        start += extent
      }
      positive.take(20).forEachIndexed { i, point ->
        val ly = y + i * JBUI.scale(18)
        g.color = COLORS[i % COLORS.size]
        g.fillRect(x + size + JBUI.scale(20), ly, JBUI.scale(12), JBUI.scale(12))
        g.color = UIUtil.getLabelForeground()
        g.drawString("${point.label.take(24)}: ${format(point.value)}", x + size + JBUI.scale(38), ly + JBUI.scale(11))
      }
    }
  }

  companion object {
    const val MAX_POINTS = 500

    private val COLORS = listOf(0x4C8BF5, 0xF5A623, 0x7ED321, 0xD0021B, 0x9013FE, 0x50E3C2, 0xB8E986, 0xF8E71C)
      .map { JBColor(Color(it), Color(it)) }

    fun points(rows: List<List<String?>>, label: Int, value: Int): List<Point> = rows.asSequence()
      .mapNotNull { row -> row.getOrNull(value)?.trim()?.toDoubleOrNull()?.let { Point(row.getOrNull(label) ?: "NULL", it) } }
      .take(MAX_POINTS).toList()

    private fun format(value: Double): String = if (value == Math.rint(value) && kotlin.math.abs(value) < 1e15) value.toLong().toString() else "%.2f".format(value)
  }
}
