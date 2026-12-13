package dev.restudio.data.elastic

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import dev.restudio.data.DataBundle
import dev.restudio.data.types.ColumnKind
import dev.restudio.data.types.ColumnType
import dev.restudio.data.types.Temporal
import dev.restudio.data.types.ValueCheck
import dev.restudio.data.types.ValueRule
import java.io.StringReader
import java.math.BigInteger

/**
 * The types of the fields from the mapping of an index. Each field can also hold an array of its type, so a cell with an
 * array or an object has its own type.
 */
internal object ElasticTypes {
  private val TEXTS = setOf("text", "keyword", "constant_keyword", "wildcard", "match_only_text", "search_as_you_type", "ip", "version")
  private val OFFSET = Regex("""([+-])(\d{1,2})(?::?(\d{2}))?""")

  private data class ObjectRule(val name: String) : ValueRule {
    override fun error(text: String): String? = if (parse(text) is JsonObject) null else DataBundle.message("elastic.type.object", name)
  }

  /** Checks each element with the type of the field. A null [element] has no check. */
  private data class ArrayRule(val element: ColumnType?) : ValueRule {
    override fun error(text: String): String? {
      val array = parse(text) as? JsonArray ?: return DataBundle.message("elastic.type.array")
      return error(array)
    }

    private fun error(array: JsonArray): String? = array.withIndex().firstNotNullOfOrNull { (i, value) ->
      when {
        element == null || value.isJsonNull -> null
        value is JsonArray -> error(value)
        else -> ValueCheck.error(element, if (value is JsonPrimitive) value.asString else value.toString())?.let { DataBundle.message("type.error.element", i + 1, it) }
      }
    }
  }

  /** The types of the top-level fields. A field with a type that only the server can check is not in the map. */
  fun of(properties: JsonObject?): Map<String, ColumnType> =
    properties?.entrySet().orEmpty().mapNotNull { (name, field) -> type(field.asJsonObject)?.let { name to it } }.toMap()

  private fun type(field: JsonObject): ColumnType? {
    val name = field.get("type")?.asString ?: "object"
    return when (name) {
      "byte" -> signed(name, 8)
      "short" -> signed(name, 16)
      "integer" -> signed(name, 32)
      "long" -> signed(name, 64)
      "unsigned_long" -> ColumnType(ColumnKind.INTEGER, name, min = BigInteger.ZERO, max = BigInteger.ONE.shiftLeft(64) - BigInteger.ONE)
      "half_float", "float", "double", "scaled_float" -> ColumnType(ColumnKind.FLOAT, name)
      "boolean" -> ColumnType(ColumnKind.BOOLEAN, name, trueText = "true", falseText = "false")
      // A date with its own format can have any form, so the server checks it. The default format also accepts the milliseconds since 1970.
      "date", "date_nanos" -> if (field.has("format")) ColumnType(ColumnKind.OTHER, name) else ColumnType(ColumnKind.TIMESTAMP, name, zone = true, loose = true)
      in TEXTS -> ColumnType(ColumnKind.TEXT, name)
      "object", "nested", "flattened" -> ColumnType(ColumnKind.JSON, name, rule = ObjectRule(name))
      else -> null
    }
  }

  /** The type of a cell with [value]. [type] is the type of its field. */
  fun cell(type: ColumnType?, value: JsonElement?): ColumnType? = when {
    value is JsonArray -> ColumnType(ColumnKind.JSON, "array", rule = ArrayRule(type))
    // A geo point can be an object too.
    value is JsonObject && type?.rule == null -> ColumnType(ColumnKind.JSON, "object", rule = ObjectRule(type?.name ?: "object"))
    else -> type
  }

  private fun signed(name: String, bits: Int): ColumnType {
    val limit = BigInteger.ONE.shiftLeft(bits - 1)
    return ColumnType(ColumnKind.INTEGER, name, min = -limit, max = limit - BigInteger.ONE)
  }

  /** The JSON of a cell [text]. Without a [type], the text decides: JSON is JSON, and other text is a string. A text that does not fit is an error. */
  fun value(type: ColumnType?, text: String?): JsonElement {
    if (text == null) return JsonNull.INSTANCE
    if (type == null) return parse(text) ?: JsonPrimitive(text)
    ValueCheck.error(type, text)?.let { throw IllegalArgumentException(it) }
    val trimmed = text.trim()
    return when (type.kind) {
      ColumnKind.INTEGER -> JsonPrimitive(trimmed.toBigInteger())
      ColumnKind.FLOAT -> JsonPrimitive(trimmed.toBigDecimal())
      ColumnKind.BOOLEAN -> JsonPrimitive(ValueCheck.boolean(trimmed)!!)
      ColumnKind.TIMESTAMP -> date(trimmed)
      ColumnKind.JSON -> parse(trimmed)!!
      else -> JsonPrimitive(text)
    }
  }

  /** The default date format needs a "T" before the time and an offset with numbers. A number is the milliseconds since 1970. */
  private fun date(text: String): JsonPrimitive {
    val value = Temporal.parse(text) ?: return JsonPrimitive(text.toBigDecimal())
    val zone = value.zone?.let(OFFSET::matchEntire)?.destructured?.let { (sign, hours, minutes) -> sign + hours.padStart(2, '0') + ":" + minutes.ifEmpty { "00" } }
    return JsonPrimitive(value.copy(zone = zone ?: value.zone).text("T"))
  }

  /** Reads [text] as one strict JSON value, or gives null. */
  fun parse(text: String): JsonElement? = runCatching {
    JsonReader(StringReader(text)).use { reader ->
      reader.strictness = Strictness.STRICT
      JsonParser.parseReader(reader).takeIf { reader.peek() == JsonToken.END_DOCUMENT }
    }
  }.getOrNull()
}
