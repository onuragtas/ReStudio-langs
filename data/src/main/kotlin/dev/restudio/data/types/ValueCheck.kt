package dev.restudio.data.types

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import dev.restudio.data.DataBundle
import java.io.IOException
import java.io.StringReader
import java.time.LocalTime

/** Checks a value against the type of its column, before the value goes to the database. */
object ValueCheck {
  private val INTEGER = Regex("""[+-]?\d+""")
  private val NUMBER = Regex("""[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d{1,4})?""")
  private val TRUE = setOf("true", "t", "yes", "y", "on", "1")
  private val FALSE = setOf("false", "f", "no", "n", "off", "0")

  /** The message for a [value] that does not fit [type], or null for a good value. A null value is always good. */
  fun error(type: ColumnType?, value: String?): String? {
    if (type == null || value == null) return null
    val text = value.trim()
    if (text.lowercase() in type.words) return null
    return when (type.kind) {
      ColumnKind.TEXT, ColumnKind.OTHER -> null
      ColumnKind.INTEGER -> integer(type, text)
      ColumnKind.DECIMAL -> decimal(type, text)
      ColumnKind.FLOAT -> if (NUMBER.matches(text)) null else message("number", type, value)
      ColumnKind.BOOLEAN -> if (boolean(text) != null || inRange(type, text) || type.loose && NUMBER.matches(text)) null else message("boolean", type, value)
      ColumnKind.DATE, ColumnKind.TIME, ColumnKind.TIMESTAMP -> temporal(type, text)
      ColumnKind.JSON -> json(text)
    }
  }

  /** The truth value of [text], or null. */
  fun boolean(text: String): Boolean? = when (text.trim().lowercase()) {
    in TRUE -> true
    in FALSE -> false
    else -> null
  }

  private fun message(key: String, type: ColumnType, value: String): String =
    DataBundle.message("type.error.$key", value.take(MAX_SHOWN), type.name)

  private fun inRange(type: ColumnType, text: String): Boolean {
    if (type.max == null || !INTEGER.matches(text)) return false
    val number = text.toBigInteger()
    return number <= type.max && (type.min == null || number >= type.min)
  }

  private fun integer(type: ColumnType, text: String): String? {
    if (type.loose) return if (NUMBER.matches(text)) null else message("number", type, text)
    if (!INTEGER.matches(text)) return message("integer", type, text)
    if (type.max != null && !inRange(type, text)) return DataBundle.message("type.error.range", type.name, type.min.toString(), type.max.toString())
    return digits(type, text)
  }

  private fun decimal(type: ColumnType, text: String): String? {
    if (!NUMBER.matches(text)) return message("number", type, text)
    return if (type.loose) null else digits(type, text)
  }

  private fun digits(type: ColumnType, text: String): String? {
    val number = text.toBigDecimal().stripTrailingZeros()
    val integerDigits = if (number.signum() == 0) 0 else maxOf(0, number.precision() - number.scale())
    if (type.integerDigits != null && integerDigits > type.integerDigits) {
      return DataBundle.message("type.error.precision", type.name, type.integerDigits)
    }
    if (type.scale != null && type.scale >= 0 && number.scale() > type.scale) return DataBundle.message("type.error.scale", type.name, type.scale)
    return null
  }

  private fun temporal(type: ColumnType, text: String): String? {
    // SQLite keeps a date as a text or as a number.
    if (type.loose && NUMBER.matches(text)) return null
    val value = Temporal.parse(text)
    val good = value != null && when (type.kind) {
      // A time in a date column gets lost, so only midnight is good.
      ColumnKind.DATE -> value.date != null && (value.time == null || value.time == LocalTime.MIDNIGHT && value.fraction.all { it == '0' })
      ColumnKind.TIME -> value.date == null && value.time != null
      else -> value.date != null
    }
    if (!good) return message(type.kind.name.lowercase(), type, text)
    return if (value.zone != null && !type.zone && !type.loose) DataBundle.message("type.error.zone", type.name) else null
  }

  private fun json(text: String): String? = try {
    JsonReader(StringReader(text)).use { reader ->
      reader.strictness = Strictness.STRICT
      reader.skipValue()
      if (reader.peek() == JsonToken.END_DOCUMENT) null else DataBundle.message("type.error.json", "")
    }
  }
  catch (e: IOException) {
    // The first line has the place of the error. The next line is a link to the documentation of the parser.
    DataBundle.message("type.error.json", e.message.orEmpty().lineSequence().first())
  }

  private const val MAX_SHOWN = 60
}
