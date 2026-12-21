package dev.restudio.data.types

import com.intellij.icons.AllIcons
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBIntSpinner
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.GridLayout
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import java.time.format.TextStyle
import java.time.temporal.WeekFields
import java.util.Locale
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * The calendar and the clock for a date, a time or both. [kind] decides which parts show.
 *
 * The panel keeps the fraction of the second and the time zone of [initial], because it has no fields for them.
 */
class DateTimePanel(private val kind: ColumnKind, private val initial: Temporal?, private val done: (String) -> Unit) : JPanel(BorderLayout(0, JBUI.scale(6))) {
  private val locale = Locale.getDefault()
  private var date: LocalDate = initial?.date ?: LocalDate.now()
  private var month: YearMonth = YearMonth.from(date)
  private val title = JBLabel("", SwingConstants.CENTER)
  private val days = JPanel(GridLayout(0, DAYS_OF_WEEK))
  private val hour = spinner(initial?.time?.hour ?: 0, 23, "hour")
  private val minute = spinner(initial?.time?.minute ?: 0, 59, "minute")
  private val second = spinner(initial?.time?.second ?: 0, 59, "second")

  init {
    border = JBUI.Borders.empty(8)
    if (kind != ColumnKind.TIME) {
      val header = JPanel(BorderLayout()).apply {
        add(InplaceButton(DataBundle.message("type.picker.previous"), AllIcons.Actions.Back) { show(month.minusMonths(1)) }, BorderLayout.WEST)
        add(title, BorderLayout.CENTER)
        add(InplaceButton(DataBundle.message("type.picker.next"), AllIcons.Actions.Forward) { show(month.plusMonths(1)) }, BorderLayout.EAST)
      }
      add(header, BorderLayout.NORTH)
      add(days, BorderLayout.CENTER)
      show(month)
    }
    val bottom = JPanel(BorderLayout())
    if (kind != ColumnKind.DATE) {
      bottom.add(JPanel(FlowLayout(FlowLayout.CENTER, JBUI.scale(2), 0)).apply {
        add(hour)
        add(JBLabel(":"))
        add(minute)
        add(JBLabel(":"))
        add(second)
      }, BorderLayout.NORTH)
    }
    bottom.add(JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
      border = JBUI.Borders.emptyTop(6)
      add(JButton(DataBundle.message("type.picker.now")).apply { addActionListener { now() } })
      add(JButton(DataBundle.message("type.picker.ok")).apply { addActionListener { done(text()) } })
    }, BorderLayout.SOUTH)
    add(bottom, BorderLayout.SOUTH)
  }

  private fun spinner(value: Int, max: Int, name: String) = JBIntSpinner(value, 0, max).apply {
    getAccessibleContext().accessibleName = DataBundle.message("type.picker.$name")
  }

  private fun show(newMonth: YearMonth) {
    month = newMonth
    title.text = month.month.getDisplayName(TextStyle.FULL_STANDALONE, locale) + " " + month.year
    days.removeAll()
    val first = WeekFields.of(locale).firstDayOfWeek
    for (i in 0L until DAYS_OF_WEEK) days.add(JBLabel(first.plus(i).getDisplayName(TextStyle.NARROW, locale), SwingConstants.CENTER))
    val empty = (month.atDay(1).dayOfWeek.value - first.value + DAYS_OF_WEEK) % DAYS_OF_WEEK
    repeat(empty) { days.add(JBLabel()) }
    for (day in 1..month.lengthOfMonth()) days.add(dayButton(month.atDay(day)))
    // Each month has six weeks, so the popup keeps its size.
    repeat(WEEKS * DAYS_OF_WEEK - empty - month.lengthOfMonth()) { days.add(JBLabel()) }
    days.revalidate()
    days.repaint()
  }

  private fun dayButton(day: LocalDate) = JButton(day.dayOfMonth.toString()).apply {
    getAccessibleContext().accessibleName = day.toString()
    margin = JBUI.emptyInsets()
    isContentAreaFilled = false
    putClientProperty("ActionToolbar.smallVariant", true)
    preferredSize = JBUI.size(34, 26)
    isSelected = day == date
    isBorderPainted = day == date
    if (day == LocalDate.now()) font = font.deriveFont(java.awt.Font.BOLD)
    addActionListener {
      date = day
      // A date needs nothing more. A timestamp still needs its time.
      if (kind == ColumnKind.DATE) done(text()) else show(month)
    }
  }

  private fun now() {
    val now = LocalDateTime.now()
    date = now.toLocalDate()
    hour.number = now.hour
    minute.number = now.minute
    second.number = now.second
    if (kind != ColumnKind.TIME) show(YearMonth.from(date))
  }

  /** The chosen value as the text of the cell. */
  internal fun text(): String {
    val time = LocalTime.of(hour.number, minute.number, second.number)
    return Temporal(date.takeIf { kind != ColumnKind.TIME }, time.takeIf { kind != ColumnKind.DATE },
                    initial?.fraction.orEmpty(), initial?.zone?.takeIf { kind != ColumnKind.DATE }).text()
  }

  private companion object {
    const val DAYS_OF_WEEK = 7
    const val WEEKS = 6
  }
}
