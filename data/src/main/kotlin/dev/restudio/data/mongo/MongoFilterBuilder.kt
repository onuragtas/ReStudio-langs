package dev.restudio.data.mongo

import org.bson.BsonArray
import org.bson.BsonBoolean
import org.bson.BsonDocument
import org.bson.BsonString
import org.bson.BsonValue

/**
 * Makes the filter JSON of the visual query builder from rows of a field, an operator and a value.
 *
 * A value is read as a cell text: `12` is a number, `true` a boolean, other text is a string. The value of
 * [Operator.IN] is a JSON array or a comma-separated list.
 */
object MongoFilterBuilder {
  enum class Operator(val symbol: String, val needsValue: Boolean = true) {
    EQ("="), NE("!="), GT(">"), GTE(">="), LT("<"), LTE("<="), IN("in"), NIN("not in"),
    EXISTS("exists", false), NOT_EXISTS("not exists", false), REGEX("regex");

    override fun toString() = symbol
  }

  data class Condition(val field: String, val operator: Operator, val value: String = "")

  /**
   * The filter of [conditions] as compact JSON. With [matchAll] each condition must match (`$and`), else one is enough
   * (`$or`). A row without a field is skipped. No rows give `{}`.
   */
  fun build(conditions: List<Condition>, matchAll: Boolean = true): String {
    val parts = conditions.filter { it.field.isNotBlank() }.map { BsonDocument(it.field.trim(), expression(it)) }
    val filter = when {
      parts.isEmpty() -> BsonDocument()
      parts.size == 1 -> parts.single()
      // Different fields with AND fit in one document, which is easier to read.
      matchAll && parts.map { it.firstKey }.distinct().size == parts.size -> BsonDocument().also { doc -> parts.forEach { doc.putAll(it) } }
      else -> BsonDocument(if (matchAll) "\$and" else "\$or", BsonArray(parts))
    }
    return filter.toJson(MongoJson.COMPACT)
  }

  private fun expression(condition: Condition): BsonValue {
    val text = condition.value.trim()
    return when (condition.operator) {
      Operator.EQ -> MongoJson.cell(text)
      Operator.NE -> BsonDocument("\$ne", MongoJson.cell(text))
      Operator.GT -> BsonDocument("\$gt", MongoJson.cell(text))
      Operator.GTE -> BsonDocument("\$gte", MongoJson.cell(text))
      Operator.LT -> BsonDocument("\$lt", MongoJson.cell(text))
      Operator.LTE -> BsonDocument("\$lte", MongoJson.cell(text))
      Operator.IN -> BsonDocument("\$in", list(text))
      Operator.NIN -> BsonDocument("\$nin", list(text))
      Operator.EXISTS -> BsonDocument("\$exists", BsonBoolean.TRUE)
      Operator.NOT_EXISTS -> BsonDocument("\$exists", BsonBoolean.FALSE)
      Operator.REGEX -> BsonDocument("\$regex", BsonString(text))
    }
  }

  private fun list(text: String): BsonArray {
    if (text.startsWith("[")) runCatching { return BsonArray.parse(text) }
    return BsonArray(text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map(MongoJson::cell))
  }
}
