package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.elastic.ElasticIndexData
import dev.restudio.data.kafka.KafkaBrowse
import dev.restudio.data.kafka.KafkaMessage
import dev.restudio.data.kafka.KafkaStart
import dev.restudio.data.model.WriteGuard
import dev.restudio.data.mongo.MongoCommand
import dev.restudio.data.mongo.MongoFilterBuilder
import dev.restudio.data.mongo.MongoFilterBuilder.Condition
import dev.restudio.data.mongo.MongoFilterBuilder.Operator
import dev.restudio.data.mongo.MongoJson
import org.bson.BsonDocument

/** The parsers and the builders of the MongoDB, Kafka and Elasticsearch editors, without a server. */
class SourceEditorsLogicTest : BasePlatformTestCase() {
  fun `test the query builder makes the filter JSON`() {
    assertEquals("{}", MongoFilterBuilder.build(emptyList()))
    assertEquals("{\"age\": {\"\$gt\": 30}}", MongoFilterBuilder.build(listOf(Condition("age", Operator.GT, "30"))))
    assertEquals("{\"name\": \"ada\", \"age\": {\"\$lte\": 40}}",
                 MongoFilterBuilder.build(listOf(Condition("name", Operator.EQ, "ada"), Condition("age", Operator.LTE, "40"), Condition(" ", Operator.EQ, "x"))))
    // The same field twice needs $and; "any" makes $or.
    assertEquals("{\"\$and\": [{\"age\": {\"\$gt\": 1}}, {\"age\": {\"\$lt\": 9}}]}",
                 MongoFilterBuilder.build(listOf(Condition("age", Operator.GT, "1"), Condition("age", Operator.LT, "9"))))
    assertEquals("{\"\$or\": [{\"a\": true}, {\"b\": {\"\$exists\": false}}]}",
                 MongoFilterBuilder.build(listOf(Condition("a", Operator.EQ, "true"), Condition("b", Operator.NOT_EXISTS)), matchAll = false))
    assertEquals("{\"tag\": {\"\$in\": [\"x\", 2]}}", MongoFilterBuilder.build(listOf(Condition("tag", Operator.IN, "x, 2"))))
    assertEquals("{\"tag\": {\"\$nin\": [\"a\", \"b\"]}}", MongoFilterBuilder.build(listOf(Condition("tag", Operator.NIN, "[\"a\", \"b\"]"))))
    assertEquals("{\"name\": {\"\$regex\": \"^a\"}}", MongoFilterBuilder.build(listOf(Condition("name", Operator.REGEX, "^a"))))
    assertEquals("{\"address.city\": {\"\$ne\": \"Paris\"}}", MongoFilterBuilder.build(listOf(Condition("address.city", Operator.NE, "Paris"))))
  }

  fun `test parses the mongosh calls of the console`() {
    assertEquals(MongoCommand.Show("dbs"), MongoCommand.parse("show dbs"))
    assertEquals(MongoCommand.Show("collections"), MongoCommand.parse("SHOW collections;"))
    assertEquals(MongoCommand.DatabaseCall("getCollectionNames", emptyList()), MongoCommand.parse("db.getCollectionNames()"))
    val kill = MongoCommand.parse("db.killOp(1234)") as MongoCommand.DatabaseCall
    assertEquals(1234, kill.args.single().asInt32().value)
    assertTrue((MongoCommand.parse("db.adminCommand({ping: 1})") as MongoCommand.RunCommand).admin)
    assertFalse((MongoCommand.parse("db.runCommand({ping: 1})") as MongoCommand.RunCommand).admin)

    val count = MongoCommand.parse("db.orders.find({a: 1}).count()") as MongoCommand.CollectionCall
    assertTrue(count.modifiers.getValue("count").isNull)
    val each = MongoCommand.parse("db.orders.find({}).sort({a: 1}).forEach(printjson)") as MongoCommand.CollectionCall
    assertEquals(setOf("sort", "forEach"), each.modifiers.keys)
    val printed = MongoCommand.parse("printjson(db.orders.findOne({a: 1}))") as MongoCommand.CollectionCall
    assertEquals("findOne", printed.method)
    assertEquals("hi", (MongoCommand.parse("print('hi')") as MongoCommand.Value).value.asString().value)
    assertTrue(runCatching { MongoCommand.parse("db.orders.find({}).map(x)") }.isFailure)
  }

  fun `test the write rules know the new mongosh calls`() {
    assertTrue(WriteGuard.isWrite("js", "db.killOp(5)"))
    assertTrue(WriteGuard.isWrite("js", "db.adminCommand({shutdown: 1})"))
    assertTrue(WriteGuard.isWrite("js", "db.createCollection('logs')"))
    assertTrue(WriteGuard.isWrite("js", "db.dropDatabase()"))
    assertFalse(WriteGuard.isWrite("js", "show dbs"))
    assertFalse(WriteGuard.isWrite("js", "db.getCollectionNames()"))
    assertFalse(WriteGuard.isWrite("js", "printjson(db.orders.find({}).count())"))
  }

  fun `test the documents become a table and JSON`() {
    val docs = listOf(BsonDocument.parse("{_id: 1, name: 'ada', address: {city: 'London'}}"), BsonDocument.parse("{_id: 2, age: 5}"))
    val table = MongoJson.table(docs, false, 0, "shop", "people")
    assertEquals(listOf("_id", "name", "address", "age"), table.columns)
    assertEquals(listOf("1", "ada", "{\"city\": \"London\"}", null), table.rows[0])
    assertTrue(table.editTarget!!.canInsert)
    assertEquals(mapOf(MongoJson.DATABASE to "shop", MongoJson.COLLECTION to "people"), table.editTarget.handle)
    assertNull(MongoJson.table(listOf(BsonDocument.parse("{name: 'x'}")), false, 0, "shop", "people").editTarget)
    assertEquals("[]", MongoJson.prettyArray(emptyList()))
    assertTrue(MongoJson.prettyArray(docs).startsWith("[\n  {"))
    assertEquals("{\"_id\": 1, \"name\": \"ada\", \"address\": {\"city\": \"London\"}}\n{\"_id\": 2, \"age\": 5}", MongoJson.lines(docs))
    val inserted = MongoJson.insertDocument(mapOf("_id" to "0123456789abcdef01234567", "n" to "5", "s" to "text"))
    assertTrue(inserted["_id"]!!.isObjectId)
    assertEquals(5, inserted.getInt32("n").value)
    assertEquals("text", inserted.getString("s").value)
    assertFalse(MongoJson.insertDocument(mapOf("n" to "1")).containsKey("_id"))
  }

  fun `test the kafka browser makes the consume command`() {
    assertEquals("consume orders --last 50", KafkaBrowse("orders", KafkaStart.LATEST, 50).command())
    assertEquals("consume orders --from-beginning --limit 10 --partition 1", KafkaBrowse("orders", KafkaStart.BEGINNING, 10, 1).command())
    assertEquals("consume \"my topic\" --offset 7 --limit 5", KafkaBrowse("my topic", KafkaStart.OFFSET, 5, offset = 7).command())
    assertEquals("consume t --since 2026-12-13T10:00:00Z --limit 5", KafkaBrowse("t", KafkaStart.TIMESTAMP, 5, timestamp = " 2026-12-13T10:00:00Z").command())
    assertTrue(runCatching { KafkaBrowse("t", KafkaStart.OFFSET, 5).command() }.isFailure)
    assertTrue(runCatching { KafkaBrowse("t", KafkaStart.TIMESTAMP, 5, timestamp = "").command() }.isFailure)
  }

  fun `test reads the headers of the produce dialog`() {
    assertEquals(listOf("source" to "test", "trace" to "a=b", "x" to "1"), KafkaMessage.parseHeaders("source=test\n\n trace = a=b\nx: 1"))
    assertEquals(emptyList<Pair<String, String>>(), KafkaMessage.parseHeaders("  \n"))
    assertTrue(runCatching { KafkaMessage.parseHeaders("novalue") }.isFailure)
  }

  fun `test makes the elasticsearch search and index bodies`() {
    assertEquals("{\"query\":{\"match_all\":{}},\"from\":0,\"size\":10,\"track_total_hits\":true}", ElasticIndexData.searchBody("", "", 0, 10).toString())
    assertEquals("{\"query\":{\"term\":{\"a\":1}},\"sort\":[{\"a\":\"desc\"}],\"from\":20,\"size\":10,\"track_total_hits\":true}",
                 ElasticIndexData.searchBody("{\"term\": {\"a\": 1}}", "[{\"a\": \"desc\"}]", 20, 10).toString())
    // A full body keeps its other keys, and the pages replace its from and size.
    assertEquals("{\"query\":{\"match_all\":{}},\"aggs\":{},\"size\":5,\"from\":5,\"track_total_hits\":true}",
                 ElasticIndexData.searchBody("{\"query\": {\"match_all\": {}}, \"aggs\": {}, \"size\": 1}", "", 5, 5).toString())
    assertEquals("{\"settings\":{\"number_of_shards\":1},\"mappings\":{\"properties\":{}}}",
                 ElasticIndexData.createBody("{\"number_of_shards\": 1}", "{\"properties\": {}}"))
    assertEquals("{}", ElasticIndexData.createBody(" ", ""))
    assertTrue(runCatching { ElasticIndexData.createBody("[1]", "") }.isFailure)
    assertTrue(runCatching { ElasticIndexData.parseObject("{\"a\": ") }.isFailure)
  }
}
