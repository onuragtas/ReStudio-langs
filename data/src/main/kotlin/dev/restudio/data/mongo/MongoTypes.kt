package dev.restudio.data.mongo

import dev.restudio.data.DataBundle
import dev.restudio.data.types.ColumnKind
import dev.restudio.data.types.ColumnType
import dev.restudio.data.types.Temporal
import dev.restudio.data.types.ValueCheck
import dev.restudio.data.types.ValueRule
import org.bson.BsonArray
import org.bson.BsonBoolean
import org.bson.BsonDateTime
import org.bson.BsonDecimal128
import org.bson.BsonDocument
import org.bson.BsonDouble
import org.bson.BsonInt32
import org.bson.BsonInt64
import org.bson.BsonNull
import org.bson.BsonObjectId
import org.bson.BsonString
import org.bson.BsonType
import org.bson.BsonValue
import org.bson.types.Decimal128
import org.bson.types.ObjectId
import java.math.BigInteger
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The types of the document fields. A field can have another type in each document, so each cell has its own type. A
 * changed cell keeps the type of its old value: `12` in a string field is the string "12".
 */
object MongoTypes {
  private const val STRING = "string"
  private const val BOOL = "bool"
  private const val DATE = "date"
  private const val INT = "int"
  private const val LONG = "long"
  private const val DOUBLE = "double"
  private const val OR = " or "

  private val NAMES = mapOf(BsonType.OBJECT_ID to "objectId", BsonType.DOCUMENT to "object", BsonType.DECIMAL128 to "decimal")
  private val FLOAT_WORDS = setOf("nan", "infinity", "-infinity")
  private val OFFSET = Regex("""([+-])(\d{1,2})(?::?(\d{2}))?(?::?(\d{2}))?""")

  /** Accepts only a text that reads as a value of [type]. */
  private data class BsonRule(val type: BsonType) : ValueRule {
    override fun error(text: String): String? =
      if (read(type, text) != null) null else DataBundle.message("mongo.type.error", text.take(MAX_SHOWN), name(type))
  }

  /** The types of one page of documents. [cells] has the types of each document in the order of the columns. */
  class Page(val columns: Map<String, ColumnType>, val cells: List<List<ColumnType?>>)

  fun of(documents: List<BsonDocument>, columns: List<String>): Page {
    val types = columns.map { column -> documents.mapNotNull { it[column] }.filterNot { it.isNull }.mapTo(LinkedHashSet()) { it.bsonType } }
    val shared = types.map { it.singleOrNull()?.let(::type) }
    val cells = documents.map { document ->
      columns.indices.map { i ->
        val value = document[columns[i]]
        if (value == null || value.isNull) shared[i] else cell(value.bsonType, types[i])
      }
    }
    // The text of a new `_id` decides if it is an ObjectId, so the user can also give another `_id`.
    val newRow = columns.indices.filterNot { columns[it] == MongoJson.ID && types[it].singleOrNull() == BsonType.OBJECT_ID }
    return Page(newRow.mapNotNull { i -> shared[i]?.let { columns[i] to it } }.toMap(), cells)
  }

  /** A whole number is wider when other documents have wider numbers in the same field: JavaScript writes 12 as an int and 12.5 as a double. */
  private fun cell(type: BsonType, others: Set<BsonType>): ColumnType = when {
    type != BsonType.INT32 && type != BsonType.INT64 -> type(type)
    BsonType.DOUBLE in others -> ColumnType(ColumnKind.FLOAT, name(type) + OR + DOUBLE, words = FLOAT_WORDS)
    type == BsonType.INT32 && BsonType.INT64 in others -> whole(INT + OR + LONG, 64)
    else -> type(type)
  }

  private fun type(type: BsonType): ColumnType = when (type) {
    BsonType.STRING -> ColumnType(ColumnKind.TEXT, STRING)
    BsonType.BOOLEAN -> ColumnType(ColumnKind.BOOLEAN, BOOL, trueText = "true", falseText = "false")
    BsonType.INT32 -> whole(INT, 32)
    BsonType.INT64 -> whole(LONG, 64)
    BsonType.DOUBLE -> ColumnType(ColumnKind.FLOAT, DOUBLE, words = FLOAT_WORDS)
    BsonType.DATE_TIME -> ColumnType(ColumnKind.TIMESTAMP, DATE, zone = true)
    BsonType.DOCUMENT, BsonType.ARRAY -> ColumnType(ColumnKind.JSON, name(type), rule = BsonRule(type))
    else -> ColumnType(ColumnKind.OTHER, name(type), rule = BsonRule(type))
  }

  private fun name(type: BsonType): String = when (type) {
    BsonType.INT32 -> INT
    BsonType.INT64 -> LONG
    else -> NAMES[type] ?: type.name.lowercase()
  }

  private fun whole(name: String, bits: Int): ColumnType {
    val limit = BigInteger.ONE.shiftLeft(bits - 1)
    return ColumnType(ColumnKind.INTEGER, name, min = -limit, max = limit - BigInteger.ONE)
  }

  /** The value of a cell [text] with the [type] of the cell. Without a type, the text decides. A text that does not fit is an error. */
  fun value(type: ColumnType?, text: String?): BsonValue {
    if (text == null) return BsonNull.VALUE
    if (type == null) return MongoJson.cell(text)
    ValueCheck.error(type, text)?.let { throw IllegalArgumentException(it) }
    val rule = type.rule
    if (rule is BsonRule) return read(rule.type, text)!!
    val trimmed = text.trim()
    return when (type.name) {
      STRING -> BsonString(text)
      BOOL -> BsonBoolean(ValueCheck.boolean(trimmed)!!)
      DATE -> BsonDateTime(millis(Temporal.parse(trimmed)!!))
      INT -> BsonInt32(trimmed.toInt())
      LONG -> BsonInt64(trimmed.toLong())
      DOUBLE -> BsonDouble(double(trimmed))
      LONG + OR + DOUBLE -> trimmed.toLongOrNull()?.let(::BsonInt64) ?: BsonDouble(double(trimmed))
      else -> trimmed.toIntOrNull()?.let(::BsonInt32) ?: trimmed.toLongOrNull()?.let(::BsonInt64) ?: BsonDouble(double(trimmed))
    }
  }

  private fun double(text: String): Double = when (text.lowercase()) {
    "nan" -> Double.NaN
    "infinity" -> Double.POSITIVE_INFINITY
    "-infinity" -> Double.NEGATIVE_INFINITY
    else -> text.toDouble()
  }

  /** MongoDB keeps a date in UTC. A text without a time zone is in UTC too, because the cells show UTC. */
  private fun millis(value: Temporal): Long {
    val time = (value.time ?: LocalTime.MIDNIGHT).withNano(value.fraction.padEnd(NANO_DIGITS, '0').toInt())
    val zone = value.zone
    val offset = zone?.let(OFFSET::matchEntire)?.destructured?.let { (sign, hours, minutes, seconds) ->
      ZoneOffset.of(listOf(sign + hours.padStart(2, '0'), minutes.ifEmpty { "00" }, seconds.ifEmpty { "00" }).joinToString(":"))
    }
    return LocalDateTime.of(value.date, time).atZone(offset ?: if (zone == null) ZoneOffset.UTC else ZoneId.of(zone)).toInstant().toEpochMilli()
  }

  /** Reads [text] as a value of [type], or gives null. */
  private fun read(type: BsonType, text: String): BsonValue? {
    val trimmed = text.trim()
    if (type == BsonType.OBJECT_ID && ObjectId.isValid(trimmed)) return BsonObjectId(ObjectId(trimmed))
    if (type == BsonType.DECIMAL128) runCatching { Decimal128.parse(trimmed) }.getOrNull()?.let { return BsonDecimal128(it) }
    return MongoJson.parse(trimmed)?.takeIf { it.bsonType == type }
  }

  /**
   * Gives [new] the number types of [old]. The cells and the document panel show a long and a whole double without their
   * type, so the JSON of an unchanged number reads as an int.
   */
  fun align(old: BsonValue?, new: BsonValue): BsonValue = when {
    old == null -> new
    new.isDocument && old.isDocument -> BsonDocument().also { result -> new.asDocument().forEach { (name, value) -> result[name] = align(old.asDocument()[name], value) } }
    new.isArray && old.isArray -> alignArray(old.asArray(), new.asArray())
    new.isInt32 && old.isInt64 -> BsonInt64(new.asInt32().value.toLong())
    new.isInt32 && old.isDouble -> BsonDouble(new.asInt32().value.toDouble())
    else -> new
  }

  /** The elements can move in an array, so an index helps only when the elements have more than one type. */
  private fun alignArray(old: BsonArray, new: BsonArray): BsonArray {
    val same = old.firstOrNull()?.takeIf { first -> !first.isDocument && !first.isArray && old.all { it.bsonType == first.bsonType } }
    return BsonArray(new.mapIndexed { i, value -> align(same ?: old.getOrNull(i), value) })
  }

  private const val MAX_SHOWN = 60
  private const val NANO_DIGITS = 9
}
