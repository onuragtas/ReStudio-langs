package dev.restudio.data.mongo

import dev.restudio.data.api.EditTarget
import dev.restudio.data.api.QueryResult
import dev.restudio.data.types.ColumnType
import org.bson.BsonDocument
import org.bson.BsonNull
import org.bson.BsonObjectId
import org.bson.BsonString
import org.bson.BsonValue
import org.bson.json.JsonMode
import org.bson.json.JsonWriterSettings
import org.bson.types.ObjectId

/** The conversions between BSON values and the texts of the console, the data grid and the JSON editors. */
object MongoJson {
  val COMPACT: JsonWriterSettings = JsonWriterSettings.builder().outputMode(JsonMode.RELAXED).build()
  /** The exact JSON of the legacy driver bridge. It keeps the BSON types, for example an Int64 or a date. */
  val EXTENDED: JsonWriterSettings = JsonWriterSettings.builder().outputMode(JsonMode.EXTENDED).build()
  val PRETTY: JsonWriterSettings = JsonWriterSettings.builder().outputMode(JsonMode.RELAXED).indent(true).build()
  private val OBJECT_ID = Regex("[0-9a-f]{24}")

  /** The handle keys of an [EditTarget] of a collection. */
  const val DATABASE = "database"
  const val COLLECTION = "collection"
  const val ID = "_id"

  /** The cell text of [value]. A string shows without quotes, a document or an array as compact JSON. */
  fun show(value: BsonValue?): String? = when {
    value == null || value.isNull -> null
    value.isString -> value.asString().value
    value.isObjectId -> value.asObjectId().value.toHexString()
    value.isDocument -> value.asDocument().toJson(COMPACT)
    value.isArray -> BsonDocument("a", value.asArray()).toJson(COMPACT).removePrefix("{\"a\": ").removeSuffix("}")
    value.isInt32 -> value.asInt32().value.toString()
    value.isInt64 -> value.asInt64().value.toString()
    value.isDouble -> value.asDouble().value.toString()
    value.isBoolean -> value.asBoolean().value.toString()
    value.isDateTime -> java.time.Instant.ofEpochMilli(value.asDateTime().value).toString()
    value.isDecimal128 -> value.asDecimal128().value.toString()
    else -> BsonDocument("v", value).toJson(COMPACT).removePrefix("{\"v\": ").removeSuffix("}")
  }

  /** Reads a cell text as a JSON value: `12` is a number, `true` a boolean, `{a: 1}` a document. Other text is a string. */
  fun cell(text: String?): BsonValue {
    if (text == null) return BsonNull.VALUE
    return parse(text) ?: BsonString(text)
  }

  /** Reads [text] as one JSON value, also in the form of the mongo shell, or gives null. */
  fun parse(text: String): BsonValue? = runCatching { BsonDocument.parse("{\"v\": $text}").takeIf { it.size == 1 }?.get("v") }.getOrNull()

  /** Reads the cell text of an `_id`. A text of 24 hex digits is an ObjectId. */
  fun id(text: String?): BsonValue =
    if (text != null && OBJECT_ID.matches(text)) BsonObjectId(ObjectId(text)) else cell(text)

  /** Parses the relaxed JSON of a document. An empty text is the empty document. */
  fun document(text: String): BsonDocument = if (text.isBlank()) BsonDocument() else BsonDocument.parse(text)

  fun pretty(document: BsonDocument): String = document.toJson(PRETTY)

  /** The documents as one pretty JSON array, for the JSON view. */
  fun prettyArray(documents: List<BsonDocument>): String =
    if (documents.isEmpty()) "[]" else documents.joinToString(",\n", "[\n", "\n]") { pretty(it).prependIndent("  ") }

  /** One line of compact JSON for each document, for the text view. */
  fun lines(documents: List<BsonDocument>): String = documents.joinToString("\n") { it.toJson(COMPACT) }

  /**
   * A table with one row for each document and one column for each top-level field. A nested value shows as JSON.
   * With a [database] and a [collection], and when each document has an `_id`, the rows can change.
   */
  fun table(documents: List<BsonDocument>, truncated: Boolean, millis: Long, database: String? = null, collection: String? = null): QueryResult.Table {
    val columns = LinkedHashSet<String>()
    documents.forEach { columns += it.keys }
    val rows = documents.map { doc -> columns.map { name -> show(doc[name]) } }
    val target = if (database != null && collection != null && ID in columns && documents.all { it.containsKey(ID) }) {
      val types = MongoTypes.of(documents, columns.toList())
      EditTarget(listOf(ID), columns - ID, mapOf(DATABASE to database, COLLECTION to collection), canInsert = true, types.columns, types.cells)
    }
    else null
    return QueryResult.Table(columns.toList(), rows, truncated, millis, target)
  }

  /** A new document from the cell texts of a new grid row. A field without one of the [types] gets its type from the text. An empty `_id` lets the server make one. */
  fun insertDocument(values: Map<String, String?>, types: Map<String, ColumnType> = emptyMap()): BsonDocument {
    val document = BsonDocument()
    values[ID]?.let { document[ID] = if (ID in types) MongoTypes.value(types[ID], it) else id(it) }
    values.forEach { (field, text) -> if (field != ID) document[field] = MongoTypes.value(types[field], text) }
    return document
  }
}
