package dev.restudio.data.grid

import dev.restudio.data.DataBundle
import java.math.BigDecimal
import java.math.MathContext

/**
 * The summary of some cell values: the selection in the status line and the statistics of a column.
 *
 * A value is a number when all values that are not null are numbers. Then [min], [max], [sum] and [avg] are numeric.
 * Otherwise [min] and [max] compare the texts, and [sum] and [avg] are null.
 */
data class Aggregates(
  val count: Int,
  val nulls: Int,
  val distinct: Int,
  val min: String?,
  val max: String?,
  val sum: String?,
  val avg: String?,
) {
  /** The text of the status line, for example "Count: 3  Sum: 6  Avg: 2  Min: 1  Max: 3". */
  fun statusText(): String = buildString {
    append(DataBundle.message("grid.aggregate.count", count))
    sum?.let { append("  ").append(DataBundle.message("grid.aggregate.sum", it)) }
    avg?.let { append("  ").append(DataBundle.message("grid.aggregate.avg", it)) }
    min?.let { append("  ").append(DataBundle.message("grid.aggregate.min", it)) }
    max?.let { append("  ").append(DataBundle.message("grid.aggregate.max", it)) }
  }

  companion object {
    fun of(values: List<String?>): Aggregates {
      val present = values.filterNotNull()
      val numbers = present.map { it.trim().toBigDecimalOrNull() }
      val numeric = present.isNotEmpty() && numbers.all { it != null }
      if (!numeric) {
        return Aggregates(values.size, values.size - present.size, present.toSet().size, present.minOrNull(), present.maxOrNull(), null, null)
      }
      val decimals = numbers.filterNotNull()
      val sum = decimals.fold(BigDecimal.ZERO, BigDecimal::add)
      val avg = sum.divide(BigDecimal(decimals.size), MathContext.DECIMAL64)
      return Aggregates(
        values.size, values.size - present.size, decimals.map { it.stripTrailingZeros() }.toSet().size,
        decimals.min().plain(), decimals.max().plain(), sum.plain(), avg.plain(),
      )
    }

    private fun BigDecimal.plain(): String = stripTrailingZeros().toPlainString()
  }
}
