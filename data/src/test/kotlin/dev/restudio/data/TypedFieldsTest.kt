package dev.restudio.data

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.openapi.util.Disposer
import dev.restudio.data.api.EditTarget
import dev.restudio.data.api.RowEdit
import dev.restudio.data.elastic.ElasticTypes
import dev.restudio.data.jdbc.ColumnTypes
import dev.restudio.data.mongo.MongoEdits
import dev.restudio.data.mongo.MongoJson
import dev.restudio.data.mongo.MongoTypes
import dev.restudio.data.mongo.MongoWrite
import dev.restudio.data.types.ArrayText
import dev.restudio.data.types.ColumnKind
import dev.restudio.data.types.ValueCheck
import dev.restudio.data.ui.ArrayDialog
import dev.restudio.data.ui.ResultTableModel
import org.bson.BsonDocument
import org.bson.BsonDouble
import org.bson.BsonInt32
import org.bson.BsonInt64
import org.bson.BsonString

/** The types of the MongoDB fields, the Elasticsearch fields and the arrays of PostgreSQL. */
class TypedFieldsTest : BasePlatformTestCase() {
  fun `test reads and writes the text of an array`() {
    for (text in listOf("{}", "{1,2,NULL}", "{\"a b\",\"\",\"null\",x}", "{\"say \\\"hi\\\"\",\"c:\\\\d\",\"{x}\",\"1,5\"}")) {
      assertEquals(text, ArrayText.format(ArrayText.flat(text)!!))
    }
    assertEquals(listOf("a b", "", "null", "x"), ArrayText.flat("{\"a b\",\"\",\"null\",x}"))
    assertEquals(listOf("1", "2", null), ArrayText.flat(" { 1 , 2 , null } "))
    assertEquals(listOf("New York"), ArrayText.flat("{New York}"))
    // The list dialog cannot show an array of arrays or other bounds.
    assertNull(ArrayText.flat("{{1,2},{3,4}}"))
    assertNull(ArrayText.flat("[0:1]={1,2}"))
    assertEquals(listOf("1", "2", "3", "4"), ArrayText.leaves("{{1,2},{3,4}}"))
    assertEquals(listOf("1", "2"), ArrayText.leaves("[0:1]={1,2}"))
    for (text in listOf("", "1,2", "{1,2", "{1,,2}", "{,}", "{1}2", "{\"a}", "{a\"b\"}")) assertNull(text, ArrayText.leaves(text))
  }

  fun `test checks the elements of an array`() {
    val ints = ColumnTypes.array("_int4", 10, 0)
    assertEquals("int4[]", ints.name)
    assertNull(ValueCheck.error(ints, "{1,NULL,{2}}"))
    assertEquals("Element 2: \"x\" is not a whole number (int4).", ValueCheck.error(ints, "{1,x}"))
    assertEquals("\"1,2\" is not an array (int4[]). Use the form {1,2,3}.", ValueCheck.error(ints, "1,2"))
    assertNotNull(ValueCheck.error(ColumnTypes.array("_varchar", 3, 0), "{abc,abcd}"))
    assertNull(ValueCheck.error(ColumnTypes.array("_uuid", 0, 0), "{anything}"))
  }

  fun `test edits an array as a list`() {
    val dialog = ArrayDialog(project, ColumnTypes.array("_int4", 10, 0), "scores", listOf("1", null, "3"))
    Disposer.register(testRootDisposable, dialog.disposable)
    val elements = dialog.elements
    assertEquals("{1,NULL,3}", dialog.text)
    assertEquals(1, elements.add(0))
    elements.setValueAt("x", 1, 1)
    assertNotNull(elements.error(1))
    elements.setValueAt("2", 1, 1)
    assertNull(elements.error(1))
    elements.removeRow(2)
    elements.exchangeRows(0, 2)
    assertEquals("{2,3,1}", dialog.text)
    elements.setValueAt(ResultTableModel.NULL, 0, 1)
    assertEquals("{NULL,3,1}", dialog.text)
  }

  private fun documents(vararg json: String): List<BsonDocument> = json.map(BsonDocument::parse)

  fun `test a MongoDB cell keeps its type`() {
    val old = documents("""{_id: ObjectId("5f1d7f3e2a0c4b1d8c9e0f11"), zip: "01234", n: 5, big: NumberLong(5), price: 1.5, ok: true, at: ISODate("2026-03-04T10:20:30Z"),
      ref: ObjectId("5f1d7f3e2a0c4b1d8c9e0f12"), dec: NumberDecimal("1.10"), o: {a: NumberLong(1), b: 2.0}, l: [NumberLong(1)]}""").single()
    val table = MongoJson.table(listOf(old), false, 0, "shop", "people")
    val model = ResultTableModel().apply { set(table) }
    fun set(field: String, text: String) = model.setValueAt(text, 0, table.columns.indexOf(field))
    fun written(): BsonDocument = (MongoEdits.writes(table.editTarget!!, model.edits()) { old }.single() as MongoWrite.Update).set

    set("zip", "12345")
    set("n", "7")
    set("big", "8")
    set("price", "2")
    set("ok", "false")
    set("at", "2026-03-04 13:20:30.5+3")
    set("ref", "5f1d7f3e2a0c4b1d8c9e0f13")
    set("dec", "2.20")
    set("o", "{\"a\": 2, \"b\": 3, \"c\": 4}")
    set("l", "[1, 2]")
    assertEquals(emptyList<Any>(), model.errors())
    assertEquals(BsonDocument.parse("""{zip: "12345", n: 7, big: NumberLong(8), price: 2.0, ok: false, at: ISODate("2026-03-04T10:20:30.500Z"),
      ref: ObjectId("5f1d7f3e2a0c4b1d8c9e0f13"), dec: NumberDecimal("2.20"), o: {a: NumberLong(2), b: 3.0, c: 4}, l: [NumberLong(1), NumberLong(2)]}"""), written())
    model.setValueAt(ResultTableModel.NULL, 0, table.columns.indexOf("n"))
    assertTrue(written().isNull("n"))

    model.revert()
    for ((field, bad) in mapOf("n" to "1.5", "big" to "x", "price" to "1,5", "ok" to "maybe", "at" to "noon", "ref" to "12", "dec" to "x", "o" to "[1]", "l" to "{}", "n" to "2147483648")) {
      set(field, bad)
      assertEquals(field, 1, model.errors().size)
      // The write has the same check, also for an import.
      assertTrue(field, runCatching { written() }.isFailure)
      model.revert()
    }
  }

  fun `test a MongoDB field has other types in other documents`() {
    val table = MongoJson.table(documents("{_id: 'a', v: 1, n: 1}", "{_id: 'b', v: 'x', n: 1.5}", "{_id: 'c', n: null}", "{_id: '7', v: NumberLong(1), s: 't'}"), false, 0, "d", "c")
    val target = table.editTarget!!
    val (v, n, s) = listOf("v", "n", "s").map(table.columns::indexOf)
    assertEquals(listOf("int or long", "string", null, "long"), target.rowTypes.map { it[v]?.name })
    // JavaScript writes 1 as an int and 1.5 as a double. Such a field accepts both.
    assertEquals(listOf("int or double", "double", null, null), target.rowTypes.map { it[n]?.name })
    assertEquals(BsonInt32(3), MongoTypes.value(target.rowTypes[0][n], "3"))
    assertEquals(BsonDouble(3.5), MongoTypes.value(target.rowTypes[0][n], "3.5"))
    assertEquals(BsonDouble(3.0), MongoTypes.value(target.rowTypes[1][n], "3"))
    assertEquals(BsonInt64(1L shl 40), MongoTypes.value(target.rowTypes[0][v], (1L shl 40).toString()))
    // A field that a document does not have gets the type of the other documents.
    assertEquals(BsonString("12"), MongoTypes.value(target.rowTypes[0][s], "12"))
    assertEquals(BsonInt32(12), MongoTypes.value(null, "12"))
    assertEquals(setOf("_id", "s"), target.types.keys)

    // The "_id" is a string, so the filter must not read "7" as a number.
    val model = ResultTableModel().apply { set(table) }
    model.toggleDelete(intArrayOf(3))
    assertEquals(MongoWrite.Delete(BsonDocument("_id", BsonString("7"))), MongoEdits.writes(target, model.edits()) { null }.single())
    val insert = MongoEdits.writes(target, listOf(RowEdit.Insert(mapOf("_id" to "8", "s" to "9", "v" to "1")))) { null }.single()
    assertEquals(MongoWrite.Insert(BsonDocument.parse("{_id: '8', s: '9', v: 1}")), insert)
  }

  fun `test a saved MongoDB document keeps its number types`() {
    val old = BsonDocument.parse("{a: NumberLong(1), b: 2.0, c: [{n: NumberLong(1)}, 'x'], d: 1}")
    val json = BsonDocument.parse(MongoJson.pretty(old))
    assertFalse(old == json)
    assertEquals(old, MongoTypes.align(old, json))
    // The user can still change a type in the document panel.
    assertEquals(BsonDocument.parse("{a: 'text', d: 1.5}"), MongoTypes.align(old, BsonDocument.parse("{a: 'text', d: 1.5}")))
  }

  fun `test one JSON value is one value`() {
    assertEquals(BsonString("1, b: 2"), MongoJson.cell("1, b: 2"))
    assertEquals(BsonInt32(1), MongoJson.cell("1"))
  }

  fun `test an Elasticsearch cell has the type of the mapping`() {
    val properties = JsonParser.parseString("""{"zip": {"type": "keyword"}, "n": {"type": "integer"}, "f": {"type": "scaled_float"}, "ok": {"type": "boolean"},
      "at": {"type": "date"}, "day": {"type": "date", "format": "dd.MM.yyyy"}, "o": {"properties": {"a": {"type": "long"}}}, "where": {"type": "geo_point"}}""").asJsonObject
    val types = ElasticTypes.of(properties)
    assertEquals(setOf("zip", "n", "f", "ok", "at", "day", "o"), types.keys)
    fun value(field: String, text: String?) = ElasticTypes.value(types[field], text).toString()
    assertEquals("\"12345\"", value("zip", "12345"))
    assertEquals("12", value("n", "12"))
    assertEquals("1.50", value("f", "1.50"))
    assertEquals("true", value("ok", "true"))
    assertEquals("\"2026-03-04T10:20:30.5+03:00\"", value("at", "2026-3-4 10:20:30.5+3"))
    assertEquals("\"2026-03-04\"", value("at", "2026-03-04"))
    assertEquals("1700000000000", value("at", "1700000000000"))
    assertEquals("\"04.03.2026\"", value("day", "04.03.2026"))
    assertEquals("{\"a\":1}", value("o", "{\"a\": 1}"))
    assertEquals("\"41.12,-71.34\"", value("where", "41.12,-71.34"))
    assertEquals("null", value("n", null))
    for ((field, bad) in mapOf("n" to "1.5", "f" to "x", "ok" to "maybe", "at" to "noon", "o" to "5")) {
      assertNotNull(field, ValueCheck.error(types[field], bad))
      assertTrue(field, runCatching { value(field, bad) }.isFailure)
    }

    // Each field can hold an array of its type.
    val array = ElasticTypes.cell(types["n"], JsonParser.parseString("[1, 2]"))!!
    assertEquals(ColumnKind.JSON, array.kind)
    assertNull(ValueCheck.error(array, "[1, 2, 3, null]"))
    assertNotNull(ValueCheck.error(array, "[1, \"x\"]"))
    assertNotNull(ValueCheck.error(array, "5"))
    assertEquals(types["n"], ElasticTypes.cell(types["n"], JsonParser.parseString("1")))
    assertEquals(ColumnKind.JSON, ElasticTypes.cell(types["where"], JsonObject())!!.kind)
  }

  fun `test a source with fixed types gives no types with its edits`() {
    val target = EditTarget(listOf("id"), setOf("n"), emptyMap(), types = mapOf("n" to ColumnTypes.array("_int4", 10, 0)))
    val model = ResultTableModel().apply { set(dev.restudio.data.api.QueryResult.Table(listOf("id", "n"), listOf(listOf("1", "{1}")), false, 0, target)) }
    model.setValueAt("{2}", 0, 1)
    assertEquals(listOf(RowEdit.Update(mapOf("id" to "1"), mapOf("n" to "{2}"))), model.edits())
  }
}
