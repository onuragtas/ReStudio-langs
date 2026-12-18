package dev.restudio.data.logs.ui

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonPrimitive
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.logs.LogFields
import dev.restudio.data.logs.LogRecord
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.JTextArea
import javax.swing.ListSelectionModel
import javax.swing.SwingConstants
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableColumnModel
import javax.swing.table.TableCellRenderer
import javax.swing.table.TableColumn
import javax.swing.text.DefaultHighlighter

/** The records of the log table. Each cell value is the record; the renderer reads the field of its column. */
class LogTableModel : AbstractTableModel() {
  var records: List<LogRecord> = emptyList()
    private set
  var columns: List<LogColumn> = emptyList()
    private set

  fun setColumns(columns: List<LogColumn>) {
    this.columns = columns
    fireTableStructureChanged()
  }

  fun setRecords(records: List<LogRecord>) {
    this.records = records
    fireTableDataChanged()
  }

  /** Adds [more] at the end, for the next page. */
  fun append(more: List<LogRecord>) {
    if (more.isEmpty()) return
    val first = records.size
    records = records + more
    fireTableRowsInserted(first, records.size - 1)
  }

  /** Adds [newer] at the top, for the live view, and keeps at most [max] records. */
  fun prepend(newer: List<LogRecord>, max: Int) {
    if (newer.isEmpty()) return
    records = (newer + records).take(max)
    fireTableDataChanged()
  }

  override fun getRowCount() = records.size
  override fun getColumnCount() = columns.size
  override fun getColumnName(column: Int) = columns[column].field
  override fun getValueAt(row: Int, column: Int): LogRecord = records[row]
  override fun getColumnClass(columnIndex: Int): Class<*> = LogRecord::class.java
}

/** What the renderer needs to know about the view. */
interface LogLook {
  val timeField: String
  val levelField: String?
  val wrap: Boolean
  val levelColors: Boolean
  val maxCellText: Int

  /** The words and the phrases of the search, for the highlight. */
  val highlights: List<String>
}

/** The texts and the colors of the cells. */
object LogCells {
  private val COMPACT = GsonBuilder().disableHtmlEscaping().create()
  private val PRETTY = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()
  private val LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
  private val UTC = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

  val LEVEL_COLORS: Map<LogFields.Level, Color> = mapOf(
    LogFields.Level.FATAL to JBColor(0xB0002D, 0xFF5370),
    LogFields.Level.ERROR to JBColor(0xD64545, 0xE06C75),
    LogFields.Level.WARN to JBColor(0xD9890B, 0xE5C07B),
    LogFields.Level.INFO to JBColor(0x3574F0, 0x548AF7),
    LogFields.Level.DEBUG to JBColor(0x8C8F99, 0x8C8F99),
    LogFields.Level.TRACE to JBColor(0xB4B7BF, 0x6F737A),
  )
  val OTHER_LEVEL: Color = JBColor(0xA0A3AB, 0x5E6167)
  private val ERROR_ROW = JBColor(Color(0xFDEDED), Color(0x3A2829))
  private val WARN_ROW = JBColor(Color(0xFFF8E6), Color(0x37321F))
  val HIGHLIGHT: Color = JBColor(Color(0xFFE78A), Color(0x6B5A1E))

  fun levelOf(record: LogRecord, levelField: String?): LogFields.Level? = levelField?.let { LogFields.level(record.text(it)) }

  fun levelColor(value: String?): Color = LogFields.level(value)?.let { LEVEL_COLORS[it] } ?: OTHER_LEVEL

  fun rowBackground(level: LogFields.Level?): Color? = when (level) {
    LogFields.Level.FATAL, LogFields.Level.ERROR -> ERROR_ROW
    LogFields.Level.WARN -> WARN_ROW
    else -> null
  }

  /** The cell text of [field] in [record], in the [format]. Null when the record does not have the field. */
  fun text(record: LogRecord, field: String, format: ColumnFormat, timeField: String, now: Instant = Instant.now()): String? {
    val isTime = format in TIME_FORMATS || format == ColumnFormat.AUTO && field == timeField
    if (isTime) {
      val time = if (field == timeField) record.time else record.fields[field]?.let(::timeOf)
      if (time != null) return time(time, if (format == ColumnFormat.AUTO) ColumnFormat.TIME_LOCAL else format, now)
    }
    if (field == SOURCE) return summary(record, timeField)
    val value = record.fields[field] ?: return null
    return when {
      value.isJsonNull -> "null"
      value is JsonPrimitive -> value.asString
      format == ColumnFormat.JSON -> PRETTY.toJson(value)
      else -> COMPACT.toJson(value)
    }
  }

  /** The pseudo field of the whole record, like the Document column of Kibana. */
  const val SOURCE = "_source"

  /** The fields of [record] as `name: value` pairs, the message first, without the time field. */
  fun summary(record: LogRecord, timeField: String): String {
    val message = LogFields.first(LogFields.MESSAGE, record.fields.keys)
    val names = listOfNotNull(message) + record.fields.keys.filter { it != message && it != timeField }
    return names.joinToString("  ") { name -> "$name: ${record.fields[name]?.let { if (it is JsonPrimitive) it.asString else COMPACT.toJson(it) }}" }
  }

  fun time(time: Instant, format: ColumnFormat, now: Instant = Instant.now()): String = when (format) {
    ColumnFormat.TIME_UTC -> UTC.format(time)
    ColumnFormat.TIME_RELATIVE -> relative(Duration.between(time, now))
    else -> LOCAL.format(time.atZone(ZoneId.systemDefault()))
  }

  /** A short text of [age], for example "45 s ago" or "3 h ago". */
  fun relative(age: Duration): String {
    val seconds = age.seconds
    return when {
      seconds < 0 -> "in ${relative(age.negated()).removeSuffix(" ago")}"
      seconds < 60 -> "$seconds s ago"
      seconds < 3600 -> "${seconds / 60} min ago"
      seconds < 86400 -> "${seconds / 3600} h ago"
      else -> "${seconds / 86400} d ago"
    }
  }

  fun pretty(value: JsonElement): String = if (value is JsonPrimitive) value.asString else PRETTY.toJson(value)

  private fun timeOf(value: JsonElement): Instant? = (value as? JsonPrimitive)?.let { primitive ->
    if (primitive.isNumber) primitive.asLong.let { if (it > 100_000_000_000L) Instant.ofEpochMilli(it) else Instant.ofEpochSecond(it) }
    else runCatching { Instant.parse(primitive.asString) }.getOrNull()
  }

  /** The words and the quoted phrases of a query, without the field names and the operators, for the highlight. */
  fun highlightTerms(query: String): List<String> {
    val terms = ArrayList<String>()
    Regex("\"([^\"]+)\"").findAll(query).forEach { terms += it.groupValues[1] }
    val rest = query.replace(Regex("\"[^\"]*\""), " ")
    for (word in rest.split(Regex("[\\s()]+"))) {
      val value = word.substringAfter(':').trim('*', '"', '\\', '>', '<', '=')
      if (value.length < 2 || value.lowercase() in setOf("and", "or", "not", "to")) continue
      if (word.endsWith(":")) continue
      terms += value
    }
    return terms.distinct()
  }

  /** The ranges of [terms] in [text], case-insensitive. */
  fun ranges(text: String, terms: List<String>): List<IntRange> {
    if (terms.isEmpty()) return emptyList()
    val lower = text.lowercase()
    val result = ArrayList<IntRange>()
    for (term in terms) {
      val needle = term.lowercase()
      var index = lower.indexOf(needle)
      while (index >= 0 && result.size < 50) {
        result += index until index + needle.length
        index = lower.indexOf(needle, index + needle.length)
      }
    }
    return result.sortedBy { it.first }.fold(ArrayList()) { merged, range ->
      val last = merged.lastOrNull()
      if (last != null && range.first <= last.last + 1) merged[merged.size - 1] = last.first..maxOf(last.last, range.last) else merged += range
      merged
    }
  }

  private val TIME_FORMATS = setOf(ColumnFormat.TIME_LOCAL, ColumnFormat.TIME_UTC, ColumnFormat.TIME_RELATIVE)
}

/**
 * Draws one cell: the level stripe on the first column, the row color of the level, the level badge, and the search
 * words in a highlight color. In the wrap mode a long text takes more lines.
 */
class LogCellRenderer(private val look: LogLook, private val model: LogTableModel, private val firstColumn: (JTable, Int) -> Boolean) : TableCellRenderer {
  private val line = object : SimpleColoredComponent() {
    var stripe: Color? = null

    override fun paintComponent(g: Graphics) {
      super.paintComponent(g)
      stripe?.let { g.color = it; g.fillRect(0, 0, JBUI.scale(3), height) }
    }
  }
  private val area = object : JTextArea() {
    var stripe: Color? = null

    override fun paintComponent(g: Graphics) {
      super.paintComponent(g)
      stripe?.let { g.color = it; g.fillRect(0, 0, JBUI.scale(3), height) }
    }
  }.apply {
    lineWrap = true
    wrapStyleWord = false
    isOpaque = true
    border = JBUI.Borders.empty(2, 6)
  }
  private val badge = LevelBadge()
  private val painter = DefaultHighlighter.DefaultHighlightPainter(LogCells.HIGHLIGHT)

  override fun getTableCellRendererComponent(table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int): Component {
    val record = value as? LogRecord ?: return line
    val modelColumn = table.convertColumnIndexToModel(column)
    val spec = model.columns.getOrNull(modelColumn) ?: return line
    val level = LogCells.levelOf(record, look.levelField)
    val background = when {
      isSelected -> table.selectionBackground
      look.levelColors -> LogCells.rowBackground(level) ?: table.background
      else -> table.background
    }
    val foreground = if (isSelected) table.selectionForeground else table.foreground
    val stripe = if (firstColumn(table, column) && look.levelColors) level?.let { LogCells.LEVEL_COLORS[it] } else null
    val raw = LogCells.text(record, spec.field, spec.format, look.timeField)
    val isLevel = spec.format == ColumnFormat.LEVEL || spec.format == ColumnFormat.AUTO && spec.field == look.levelField
    if (isLevel && raw != null) {
      badge.set(LogFields.levelLabel(raw), LogCells.levelColor(raw), background, stripe)
      return badge
    }
    val limit = look.maxCellText.takeIf { it > 0 } ?: Int.MAX_VALUE
    val numeric = spec.format == ColumnFormat.NUMBER || spec.format == ColumnFormat.AUTO && record.fields[spec.field]?.let { it is JsonPrimitive && it.isNumber } == true
    if (look.wrap && raw != null && !numeric) {
      area.text = if (raw.length > limit * 4) raw.take(limit * 4) + "…" else raw
      area.font = table.font
      area.background = background
      area.foreground = foreground
      area.stripe = stripe
      area.highlighter.removeAllHighlights()
      if (!isSelected) LogCells.ranges(area.text, look.highlights).forEach { area.highlighter.addHighlight(it.first, it.last + 1, painter) }
      return area
    }
    line.clear()
    line.font = table.font
    line.background = background
    line.isOpaque = true
    line.stripe = stripe
    line.border = JBUI.Borders.empty(0, 6)
    line.setTextAlign(if (numeric) SwingConstants.RIGHT else SwingConstants.LEFT)
    if (raw == null) {
      line.append("-", SimpleTextAttributes.GRAYED_ATTRIBUTES)
      return line
    }
    val text = raw.replace("\r\n", " ⏎ ").replace('\n', '⏎').let { if (it.length > limit) it.take(limit) + "…" else it }
    val plain = SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, foreground)
    val marked = SimpleTextAttributes(LogCells.HIGHLIGHT, foreground, null, SimpleTextAttributes.STYLE_PLAIN)
    var at = 0
    for (range in if (isSelected) emptyList() else LogCells.ranges(text, look.highlights)) {
      if (range.first > at) line.append(text.substring(at, range.first), plain)
      line.append(text.substring(range.first, range.last + 1), marked)
      at = range.last + 1
    }
    if (at < text.length) line.append(text.substring(at), plain)
    return line
  }

  /** The height of [record] in the wrap mode for the column [width]. */
  fun wrapHeight(table: JTable, record: LogRecord, spec: LogColumn, width: Int): Int {
    val raw = LogCells.text(record, spec.field, spec.format, look.timeField) ?: return 0
    area.text = raw.take((look.maxCellText.takeIf { it > 0 } ?: 2000) * 4)
    area.font = table.font
    area.setSize(width.coerceAtLeast(20), Short.MAX_VALUE.toInt())
    return area.preferredSize.height
  }

  /** A colored round badge with the level text. */
  private class LevelBadge : JPanel(BorderLayout()) {
    private var text = ""
    private var color: Color = LogCells.OTHER_LEVEL
    private var stripe: Color? = null

    fun set(text: String, color: Color, background: Color, stripe: Color?) {
      this.text = text.uppercase()
      this.color = color
      this.background = background
      this.stripe = stripe
    }

    override fun paintComponent(g: Graphics) {
      super.paintComponent(g)
      val g2 = g.create() as Graphics2D
      try {
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        stripe?.let { g2.color = it; g2.fillRect(0, 0, JBUI.scale(3), height) }
        g2.font = UIUtil.getLabelFont().deriveFont(Font.BOLD, UIUtil.getFontSize(UIUtil.FontSize.SMALL))
        val metrics = g2.fontMetrics
        val padding = JBUI.scale(5)
        val badgeWidth = metrics.stringWidth(text) + padding * 2
        val badgeHeight = metrics.height
        val x = JBUI.scale(8)
        val y = (height - badgeHeight) / 2
        g2.color = color
        g2.fillRoundRect(x, y, badgeWidth, badgeHeight, JBUI.scale(6), JBUI.scale(6))
        g2.color = JBColor.WHITE
        g2.drawString(text, x + padding, y + metrics.ascent)
      }
      finally {
        g2.dispose()
      }
    }
  }
}

/**
 * The log table: the pinned columns in a second table on the left, which does not scroll to the side. Both tables use
 * one model and one selection.
 */
class LogTables(val model: LogTableModel, look: LogLook) {
  val main = object : JBTable(model) {
    // The last column fills the free width; a wider table scrolls to the side.
    override fun getScrollableTracksViewportWidth(): Boolean = preferredSize.width < (parent?.width ?: 0)
  }
  val pinned = JBTable(model)
  val renderer = LogCellRenderer(look, model) { table, column -> column == 0 && (table === pinned || pinned.columnCount == 0) }

  init {
    for (table in listOf(main, pinned)) {
      table.autoCreateColumnsFromModel = false
      table.setDefaultRenderer(LogRecord::class.java, renderer)
      table.setShowGrid(false)
      table.intercellSpacing = JBUI.size(0, 0)
      table.selectionModel.selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION
      table.tableHeader.reorderingAllowed = true
      table.setEnableAntialiasing(true)
    }
    main.autoResizeMode = JTable.AUTO_RESIZE_LAST_COLUMN
    pinned.autoResizeMode = JTable.AUTO_RESIZE_OFF
    pinned.selectionModel = main.selectionModel
  }

  /** Builds the column models of both tables from [columns]. The model must have the same columns. */
  fun applyColumns(columns: List<LogColumn>) {
    val mainColumns = DefaultTableColumnModel()
    val pinnedColumns = DefaultTableColumnModel()
    columns.forEachIndexed { index, spec ->
      val column = TableColumn(index).apply {
        headerValue = spec.field
        identifier = spec.field
        preferredWidth = JBUI.scale(if (spec.width > 0) spec.width else defaultWidth(spec, columns))
        width = preferredWidth
      }
      (if (spec.pinned) pinnedColumns else mainColumns).addColumn(column)
    }
    main.columnModel = mainColumns
    pinned.columnModel = pinnedColumns
    val pinnedWidth = (0 until pinnedColumns.columnCount).sumOf { pinnedColumns.getColumn(it).preferredWidth }
    pinned.preferredScrollableViewportSize = java.awt.Dimension(pinnedWidth, 0)
  }

  /** The columns in their shown order with their widths, after the user moved or resized them. */
  fun currentColumns(): List<LogColumn> {
    val byField = model.columns.associateBy { it.field }
    fun read(table: JTable) = (0 until table.columnModel.columnCount).map { table.columnModel.getColumn(it) }.mapNotNull { column ->
      byField[column.identifier as String]?.copy(width = JBUI.unscale(column.width))
    }
    return read(pinned) + read(main)
  }

  /** Sets the row heights: one line, or the wrapped text of the longest cell. */
  fun updateRowHeights(wrap: Boolean, density: Density) {
    val base = main.getFontMetrics(main.font).height + JBUI.scale(when (density) { Density.COMPACT -> 4; Density.NORMAL -> 8; Density.SPACIOUS -> 14 })
    for (table in listOf(main, pinned)) table.rowHeight = base
    if (!wrap || model.rowCount == 0) return
    val columns = (0 until main.columnCount).map { main to it } + (0 until pinned.columnCount).map { pinned to it }
    for (row in 0 until minOf(model.rowCount, MAX_WRAPPED_ROWS)) {
      val record = model.records[row]
      var height = base
      for ((table, column) in columns) {
        val spec = model.columns[table.convertColumnIndexToModel(column)]
        val width = table.columnModel.getColumn(column).width - JBUI.scale(12)
        height = maxOf(height, minOf(renderer.wrapHeight(table, record, spec, width), base * MAX_LINES))
      }
      if (height != base) {
        main.setRowHeight(row, height)
        pinned.setRowHeight(row, height)
      }
    }
  }

  private fun defaultWidth(spec: LogColumn, columns: List<LogColumn>): Int = when {
    spec.format in setOf(ColumnFormat.TIME_LOCAL, ColumnFormat.TIME_UTC) || spec.field.contains("time", ignoreCase = true) -> 190
    spec.format == ColumnFormat.LEVEL || LogFields.LEVEL.contains(spec.field) -> 80
    spec == columns.last() -> 600
    else -> 150
  }

  companion object {
    private const val MAX_WRAPPED_ROWS = 3000
    private const val MAX_LINES = 30
  }
}
