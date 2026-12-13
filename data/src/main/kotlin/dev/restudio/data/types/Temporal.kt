package dev.restudio.data.types

import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalTime

/**
 * A date, a time or both, from the ISO text that the databases show: `2026-12-13`, `10:20:30.5`,
 * `2026-12-13 10:20:30+03:00`. The [fraction] is the digits of the second as the text has them.
 */
data class Temporal(val date: LocalDate?, val time: LocalTime?, val fraction: String, val zone: String?) {
  /** The text in the form of the databases. [separator] is between the date and the time. */
  fun text(separator: String = " "): String {
    val clock = time?.let { "%02d:%02d:%02d".format(java.util.Locale.ROOT, it.hour, it.minute, it.second) + if (fraction.isEmpty()) "" else ".$fraction" }
    return listOfNotNull(date?.toString(), clock).joinToString(separator) + zone.orEmpty()
  }

  companion object {
    private val PATTERN = Regex(
      """(?:(\d{4,6})-(\d{1,2})-(\d{1,2}))?(?:(?<=\d)[T ](?=\d))?(?:(\d{1,2}):(\d{2})(?::(\d{2})(?:\.(\d{0,9}))?)?)?""" +
      """\s*(Z|[+-]\d{1,2}(?::?\d{2}){0,2}|[A-Za-z]+(?:/[A-Za-z_+\-0-9]+)+|UTC|GMT)?""")

    /** Reads [text], or gives null when it is not an ISO date or time. */
    fun parse(text: String): Temporal? {
      val groups = PATTERN.matchEntire(text.trim())?.groupValues ?: return null
      val (year, month, day, hour, minute) = groups.drop(1)
      if (year.isEmpty() && hour.isEmpty()) return null
      // A date and a time need a separator between them.
      if (year.isNotEmpty() && hour.isNotEmpty() && !Regex("""-\d{1,2}[T ]\d""").containsMatchIn(text)) return null
      return try {
        Temporal(
          if (year.isEmpty()) null else LocalDate.of(year.toInt(), month.toInt(), day.toInt()),
          if (hour.isEmpty()) null else LocalTime.of(hour.toInt(), minute.toInt(), groups[6].ifEmpty { "0" }.toInt()),
          groups[7],
          groups[8].ifEmpty { null },
        )
      }
      catch (_: DateTimeException) {
        null
      }
    }
  }
}
