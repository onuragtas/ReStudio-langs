package dev.restudio.data.logs.ui

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.logs.LogFields
import dev.restudio.data.logs.LogHistogram
import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleRole
import javax.swing.JPanel

/**
 * The bars of the record count over time. Each bar has the colors of its levels. A drag over the bars selects a time
 * range, and [onSelect] gets it. The tooltip shows the counts of the bar under the mouse.
 */
class LogHistogramPanel(private val onSelect: (Instant, Instant) -> Unit) : JPanel() {
  var histogram: LogHistogram? = null
    set(value) {
      field = value
      repaint()
    }
  var range: Pair<Instant, Instant>? = null
    set(value) {
      field = value
      repaint()
    }
  /** The error of the last histogram search. The panel shows it in place of the bars. */
  var error: String? = null
    set(value) {
      field = value
      repaint()
    }
  var loading: Boolean = false
    set(value) {
      field = value
      repaint()
    }

  private var dragStart: Int? = null
  private var dragEnd: Int? = null

  init {
    preferredSize = JBUI.size(400, 84)
    minimumSize = JBUI.size(100, 60)
    toolTipText = ""
    val mouse = object : MouseAdapter() {
      override fun mousePressed(e: MouseEvent) {
        dragStart = e.x
        dragEnd = e.x
      }

      override fun mouseDragged(e: MouseEvent) {
        dragEnd = e.x
        repaint()
      }

      override fun mouseReleased(e: MouseEvent) {
        val start = dragStart
        val end = dragEnd
        dragStart = null
        dragEnd = null
        repaint()
        if (start == null || end == null || kotlin.math.abs(end - start) < JBUI.scale(4)) return
        val from = timeAt(minOf(start, end)) ?: return
        val to = timeAt(maxOf(start, end)) ?: return
        onSelect(from, to)
      }
    }
    addMouseListener(mouse)
    addMouseMotionListener(mouse)
  }

  private val plot get() = JBUI.insets(6, 8, 18, 8).let { java.awt.Rectangle(it.left, it.top, width - it.left - it.right, height - it.top - it.bottom) }

  /** The time at the x position, between the start and the end of the range. */
  private fun timeAt(x: Int): Instant? {
    val (from, to) = range ?: return null
    val area = plot
    val ratio = ((x - area.x).toDouble() / area.width).coerceIn(0.0, 1.0)
    return Instant.ofEpochMilli(from.toEpochMilli() + ((to.toEpochMilli() - from.toEpochMilli()) * ratio).toLong())
  }

  override fun getToolTipText(event: MouseEvent): String? {
    val data = histogram ?: return null
    val bucket = bucketAt(event.x, data) ?: return null
    val levels = bucket.levels.entries.sortedByDescending { it.value }.joinToString("<br>") { (level, count) -> "$level: $count" }
    val end = bucket.start.plusMillis(data.intervalMillis)
    return "<html><b>${format(bucket.start, true)} – ${format(end, true)}</b><br>${DataBundle.message("logs.histogram.count", bucket.count)}" +
           (if (levels.isNotEmpty()) "<br>$levels" else "") + "</html>"
  }

  private fun bucketAt(x: Int, data: LogHistogram): LogHistogram.Bucket? {
    val time = timeAt(x) ?: return null
    return data.buckets.lastOrNull { !it.start.isAfter(time) }
  }

  override fun paintComponent(g: Graphics) {
    super.paintComponent(g)
    val g2 = g.create() as Graphics2D
    try {
      g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
      g2.font = UIUtil.getLabelFont(UIUtil.FontSize.SMALL)
      val area = plot
      val data = histogram
      val (from, to) = range ?: return
      val span = (to.toEpochMilli() - from.toEpochMilli()).coerceAtLeast(1).toDouble()
      g2.color = JBColor.border()
      g2.drawLine(area.x, area.y + area.height, area.x + area.width, area.y + area.height)
      if (data != null && data.buckets.isNotEmpty()) {
        val max = data.buckets.maxOf { it.count }.coerceAtLeast(1)
        val barWidth = (data.intervalMillis / span * area.width).coerceAtLeast(1.0)
        for (bucket in data.buckets) {
          val x = area.x + (bucket.start.toEpochMilli() - from.toEpochMilli()) / span * area.width
          if (x + barWidth < area.x || x > area.x + area.width) continue
          var y = (area.y + area.height).toDouble()
          val parts = if (bucket.levels.isEmpty()) listOf<Pair<Color, Long>>(BAR to bucket.count)
                      else bucket.levels.entries.sortedBy { order(it.key) }.map { LogCells.levelColor(it.key) to it.value } +
                           listOfNotNull((bucket.count - bucket.levels.values.sum()).takeIf { it > 0 }?.let { BAR to it })
          for ((color, count) in parts) {
            val h = count.toDouble() / max * area.height
            g2.color = color
            g2.fillRect((x + 0.5).toInt(), (y - h).toInt(), (barWidth - 1).coerceAtLeast(1.0).toInt(), kotlin.math.ceil(h).toInt())
            y -= h
          }
        }
        g2.color = UIUtil.getContextHelpForeground()
        g2.drawString(max.toString(), area.x + JBUI.scale(2), area.y + g2.fontMetrics.ascent)
      }
      else if (!loading) {
        g2.color = UIUtil.getContextHelpForeground()
        val text = error?.let { DataBundle.message("logs.histogram.error", it.lineSequence().first().take(160)) } ?: DataBundle.message("logs.histogram.empty")
        g2.drawString(text, area.x + (area.width - g2.fontMetrics.stringWidth(text)) / 2, area.y + area.height / 2)
      }
      // The time labels at the start, the middle and the end.
      g2.color = UIUtil.getContextHelpForeground()
      val short = span < 2 * 86_400_000.0
      val baseline = height - JBUI.scale(4)
      val labels = listOf(from, Instant.ofEpochMilli((from.toEpochMilli() + to.toEpochMilli()) / 2), to)
      labels.forEachIndexed { index, time ->
        val text = format(time, !short)
        val textWidth = g2.fontMetrics.stringWidth(text)
        val x = when (index) { 0 -> area.x; 1 -> area.x + (area.width - textWidth) / 2; else -> area.x + area.width - textWidth }
        g2.drawString(text, x, baseline)
      }
      val start = dragStart
      val end = dragEnd
      if (start != null && end != null && start != end) {
        g2.color = SELECTION
        g2.fillRect(minOf(start, end), area.y, kotlin.math.abs(end - start), area.height)
      }
    }
    finally {
      g2.dispose()
    }
  }

  private fun order(level: String) = LogFields.level(level)?.ordinal ?: 99

  private fun format(time: Instant, withDate: Boolean): String =
    (if (withDate) DATE_TIME else TIME).format(time.atZone(ZoneId.systemDefault()))

  override fun getAccessibleContext(): AccessibleContext {
    if (accessibleContext == null) {
      accessibleContext = object : AccessibleJComponent() {
        override fun getAccessibleRole() = AccessibleRole.PANEL
        override fun getAccessibleName() = DataBundle.message("logs.histogram.name")
        override fun getAccessibleDescription() = histogram?.let { data -> DataBundle.message("logs.histogram.count", data.buckets.sumOf { it.count }) }
      }
    }
    return accessibleContext
  }

  override fun getMinimumSize(): Dimension = JBUI.size(100, 60)

  companion object {
    private val BAR = JBColor(0x7A9FD6, 0x4F6F9F)
    private val SELECTION = JBColor(Color(53, 116, 240, 60), Color(84, 138, 247, 70))
    private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val DATE_TIME = DateTimeFormatter.ofPattern("MMM d, HH:mm")
  }
}
