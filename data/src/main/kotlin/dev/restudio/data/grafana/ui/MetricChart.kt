package dev.restudio.data.grafana.ui

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.grafana.MetricSeries
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Path2D
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.JPanel
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/**
 * A line chart of metric series over time. A line breaks where the series has no point for more than twice the step,
 * so a stopped metric shows as a gap. The mouse shows the values of the nearest time.
 */
class MetricChart : JPanel(null) {
  var series: List<MetricSeries> = emptyList()
    private set
  private var from: Instant = Instant.EPOCH
  private var to: Instant = Instant.EPOCH
  private var step: Duration = Duration.ofMinutes(1)

  /** The index of the series that the table selected, or -1. The chart draws it thicker. */
  var highlighted: Int = -1
    set(value) {
      field = value
      repaint()
    }

  /** The series that the user turned off in the table. */
  val hidden: MutableSet<Int> = HashSet()

  private var hover: Int? = null

  /** The marks on the time axis, such as deploys and alert changes, with their texts. */
  var annotations: List<Pair<Instant, String>> = emptyList()
    set(value) {
      field = value
      repaint()
    }

  init {
    isOpaque = true
    getAccessibleContext().accessibleName = DataBundle.message("grafana.chart.name")
    val mouse = object : MouseAdapter() {
      override fun mouseMoved(e: MouseEvent) {
        hover = e.x
        toolTipText = tooltip(e.x)
        repaint()
      }

      override fun mouseExited(e: MouseEvent) {
        hover = null
        repaint()
      }
    }
    addMouseListener(mouse)
    addMouseMotionListener(mouse)
  }

  fun show(series: List<MetricSeries>, from: Instant, to: Instant, step: Duration) {
    this.series = series
    this.from = from
    this.to = to
    this.step = step
    hidden.clear()
    highlighted = -1
    repaint()
  }

  private val plotLeft get() = JBUI.scale(64)
  private val plotRight get() = width - JBUI.scale(12)
  private val plotTop get() = JBUI.scale(10)
  private val plotBottom get() = height - JBUI.scale(26)

  private fun visible() = series.withIndex().filter { it.index !in hidden }

  private fun valueRange(): Pair<Double, Double> {
    val values = visible().flatMap { it.value.points }.map { it.value }.filter { it.isFinite() }
    if (values.isEmpty()) return 0.0 to 1.0
    var low = values.min()
    var high = values.max()
    if (low > 0 && low < high * 0.5) low = 0.0
    if (low == high) {
      low -= if (low == 0.0) 1.0 else abs(low) * 0.1
      high += if (high == 0.0) 1.0 else abs(high) * 0.1
    }
    return low to high
  }

  private fun x(time: Instant): Double {
    val span = Duration.between(from, to).toMillis().coerceAtLeast(1)
    return plotLeft + (plotRight - plotLeft) * Duration.between(from, time).toMillis().toDouble() / span
  }

  private fun time(x: Int): Instant {
    val span = Duration.between(from, to).toMillis()
    val ratio = ((x - plotLeft).toDouble() / (plotRight - plotLeft).coerceAtLeast(1)).coerceIn(0.0, 1.0)
    return from.plusMillis((span * ratio).toLong())
  }

  override fun paintComponent(g: Graphics) {
    val g2 = g.create() as Graphics2D
    try {
      g2.color = UIUtil.getPanelBackground()
      g2.fillRect(0, 0, width, height)
      g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
      g2.font = UIUtil.getLabelFont(UIUtil.FontSize.SMALL)
      val metrics = g2.fontMetrics
      if (series.isEmpty()) {
        val text = DataBundle.message("grafana.chart.empty")
        g2.color = UIUtil.getContextHelpForeground()
        g2.drawString(text, (width - metrics.stringWidth(text)) / 2, height / 2)
        return
      }
      val (low, high) = valueRange()
      val ticks = ticks(low, high)
      val top = ticks.last().coerceAtLeast(high)
      val bottom = ticks.first().coerceAtMost(low)
      fun y(value: Double) = plotBottom - (plotBottom - plotTop) * (value - bottom) / (top - bottom).takeIf { it != 0.0 }.let { it ?: 1.0 }

      // The grid and the axis labels.
      g2.color = GRID
      for (tick in ticks) {
        val ty = y(tick).toInt()
        g2.drawLine(plotLeft, ty, plotRight, ty)
        val label = format(tick)
        g2.color = UIUtil.getContextHelpForeground()
        g2.drawString(label, plotLeft - JBUI.scale(6) - metrics.stringWidth(label), ty + metrics.ascent / 2)
        g2.color = GRID
      }
      val formatter = timeFormat()
      val count = ((plotRight - plotLeft) / JBUI.scale(110)).coerceAtLeast(2)
      for (i in 0..count) {
        val time = from.plusMillis(Duration.between(from, to).toMillis() * i / count)
        val tx = x(time).toInt()
        g2.color = GRID
        g2.drawLine(tx, plotTop, tx, plotBottom)
        val label = formatter.format(time.atZone(ZoneId.systemDefault()))
        g2.color = UIUtil.getContextHelpForeground()
        val lx = (tx - metrics.stringWidth(label) / 2).coerceIn(plotLeft, plotRight - metrics.stringWidth(label))
        g2.drawString(label, lx, plotBottom + metrics.ascent + JBUI.scale(4))
      }

      // The lines. A gap of more than two steps breaks a line.
      val limit = step.multipliedBy(2)
      for ((index, item) in visible()) {
        val path = Path2D.Double()
        var open = false
        var previous: Instant? = null
        for (point in item.points) {
          if (!point.value.isFinite()) {
            open = false
            continue
          }
          val px = x(point.time)
          val py = y(point.value)
          if (!open || previous != null && Duration.between(previous, point.time) > limit) path.moveTo(px, py) else path.lineTo(px, py)
          open = true
          previous = point.time
        }
        g2.color = color(index)
        g2.stroke = BasicStroke(JBUI.pixScale() * if (index == highlighted) 3f else 1.5f)
        g2.draw(path)
        // A series with one point is a dot.
        item.points.singleOrNull()?.takeIf { it.value.isFinite() }?.let { point ->
          val r = JBUI.scale(3)
          g2.fillOval(x(point.time).toInt() - r, y(point.value).toInt() - r, 2 * r, 2 * r)
        }
      }
      // The annotations: a dashed line and a mark below the axis.
      g2.color = ANNOTATION
      g2.stroke = BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(4f, 3f), 0f)
      for ((time, _) in annotations) {
        if (time.isBefore(from) || time.isAfter(to)) continue
        val ax = x(time).toInt()
        g2.drawLine(ax, plotTop, ax, plotBottom)
        val size = JBUI.scale(4)
        g2.fillPolygon(intArrayOf(ax - size, ax + size, ax), intArrayOf(plotBottom + size * 2, plotBottom + size * 2, plotBottom), 3)
      }
      hover?.takeIf { it in plotLeft..plotRight }?.let { hx ->
        g2.color = UIUtil.getContextHelpForeground()
        g2.stroke = BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(3f, 3f), 0f)
        g2.drawLine(hx, plotTop, hx, plotBottom)
      }
    }
    finally {
      g2.dispose()
    }
  }

  /** The values of the visible series at the time under [x], as HTML. */
  private fun tooltip(x: Int): String? {
    if (series.isEmpty() || x !in plotLeft..plotRight) return null
    val time = time(x)
    val marks = annotations.filter { abs(x(it.first) - x) <= JBUI.scale(4) }
    if (marks.isNotEmpty()) {
      return "<html>" + marks.joinToString("<br>") { (at, text) -> "<b>${timeFormat().format(at.atZone(ZoneId.systemDefault()))}</b> ${escape(text)}" } + "</html>"
    }
    val rows = visible().mapNotNull { (index, item) ->
      val point = item.points.minByOrNull { abs(Duration.between(it.time, time).toMillis()) } ?: return@mapNotNull null
      if (abs(Duration.between(point.time, time).toMillis()) > step.multipliedBy(2).toMillis()) return@mapNotNull null
      Triple(index, item, point.value)
    }.sortedByDescending { it.third }.take(15)
    if (rows.isEmpty()) return null
    val header = timeFormat().format(time.atZone(ZoneId.systemDefault()))
    val legends = MetricSeries.legends(series)
    val body = rows.joinToString("") { (index, _, value) ->
      val rgb = String.format("#%06x", color(index).rgb and 0xFFFFFF)
      "<tr><td><font color='$rgb'>&#9632;</font> ${escape(legends[index])}</td><td align='right'>${format(value)}</td></tr>"
    }
    return "<html><b>$header</b><table>$body</table></html>"
  }

  private fun timeFormat(): DateTimeFormatter =
    DateTimeFormatter.ofPattern(if (Duration.between(from, to) > Duration.ofDays(1)) "MM-dd HH:mm" else "HH:mm:ss")

  companion object {
    private val GRID = JBColor(Color(0xE4E6EB), Color(0x393B40))
    private val ANNOTATION = JBColor(Color(0xE08A00), Color(0xF2A33A))

    private val PALETTE = listOf(
      JBColor(0x3574F0, 0x548AF7), JBColor(0x1F9E5A, 0x57C38A), JBColor(0xE06C00, 0xF29C4A), JBColor(0xC94F4F, 0xE57373),
      JBColor(0x8C5BD6, 0xAE8BEA), JBColor(0x0E9AA7, 0x4FC3CF), JBColor(0xB58B00, 0xE5C07B), JBColor(0xD2569B, 0xEC8FC1),
    )

    fun color(index: Int): Color = PALETTE[index % PALETTE.size]

    /** About five round values from [low] to [high]. */
    fun ticks(low: Double, high: Double, count: Int = 5): List<Double> {
      val raw = (high - low) / count
      if (raw <= 0 || !raw.isFinite()) return listOf(low, high)
      val magnitude = 10.0.pow(floor(log10(raw)))
      val step = listOf(1.0, 2.0, 2.5, 5.0, 10.0).map { it * magnitude }.first { it >= raw }
      val first = floor(low / step).toLong()
      val last = ceil(high / step).toLong()
      // A multiple of the step, rounded to 12 digits, so that 3 × 0.2 is 0.6.
      return (first..last).map { (it * step).toBigDecimal().round(java.math.MathContext(12)).toDouble() }
    }

    /** A short text of [value]: 1.2k, 3.4M, 0.0012 or 12.5. It uses a dot in every locale, as Grafana does. */
    fun format(value: Double): String {
      if (!value.isFinite()) return value.toString()
      val size = abs(value)
      fun digits(number: Double, count: Int) =
        String.format(java.util.Locale.ROOT, "%.${count}g", number).let { if (it.contains('.') && !it.contains('e')) it.trimEnd('0').trimEnd('.') else it }
      return when {
        size >= 1e9 -> digits(value / 1e9, 3) + "G"
        size >= 1e6 -> digits(value / 1e6, 3) + "M"
        size >= 1e4 -> digits(value / 1e3, 3) + "k"
        size == 0.0 -> "0"
        size < 0.01 -> digits(value, 3)
        else -> digits(value, 4)
      }
    }

    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
  }
}
