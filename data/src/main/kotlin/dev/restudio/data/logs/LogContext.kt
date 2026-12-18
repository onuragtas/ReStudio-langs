package dev.restudio.data.logs

import java.time.Instant

/** The records just before and just after a time, like the surrounding documents of Kibana. */
object LogContext {
  /** How far the search looks to each side of the time. */
  const val WINDOW_SECONDS = 86_400L

  /**
   * The [before] records at or before [time], the oldest first, and the [after] records after [time]. A record at the
   * same time as the anchor is on the older side, so the anchor is the last record of that side.
   */
  fun around(logs: LogSource, stream: LogStream, time: Instant, filters: List<LogFilter>, before: Int, after: Int,
             fields: List<String> = emptyList()): Pair<List<LogRecord>, List<LogRecord>> {
    val base = LogQuery(stream, "", logs.languages.first(), TimeRange.Absolute(time, time), filters, fields = fields)
    fun search(from: Instant, to: Instant, size: Int, ascending: Boolean): List<LogRecord> {
      val range = TimeRange.Absolute(from, to)
      return logs.search(base.copy(range = range, resolved = range.resolve(), size = size, ascending = ascending)).records
    }
    val older = if (before <= 0) emptyList() else search(time.minusSeconds(WINDOW_SECONDS), time.plusMillis(1), before, false).reversed()
    val newer = if (after <= 0) emptyList() else search(time.plusMillis(1), time.plusSeconds(WINDOW_SECONDS), after, true)
    return older to newer
  }
}
