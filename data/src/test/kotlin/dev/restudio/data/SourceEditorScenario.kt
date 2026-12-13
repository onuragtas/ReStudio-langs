package dev.restudio.data

import dev.restudio.data.api.DataSession
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.RowEdit
import dev.restudio.data.elastic.ElasticIndexData
import dev.restudio.data.kafka.KafkaBrowse
import dev.restudio.data.kafka.KafkaData
import dev.restudio.data.kafka.KafkaMessage
import dev.restudio.data.kafka.KafkaStart
import dev.restudio.data.kafka.ResetTarget
import dev.restudio.data.mongo.MongoCollectionData
import dev.restudio.data.mongo.MongoFilterBuilder
import dev.restudio.data.mongo.MongoFilterBuilder.Condition
import dev.restudio.data.mongo.MongoFilterBuilder.Operator
import dev.restudio.data.mongo.MongoJson
import dev.restudio.data.mongo.MongoQuery
import dev.restudio.data.mongo.MongoServerData
import dev.restudio.data.ui.ResultTableModel
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertNull
import junit.framework.TestCase.assertTrue
import org.apache.kafka.common.TopicPartition
import org.bson.BsonDocument
import org.bson.BsonString
import java.time.Instant

private fun message(session: DataSession, text: String) = (session.execute(text) as QueryResult.Message).text
private fun table(session: DataSession, text: String) = session.execute(text) as QueryResult.Table

/**
 * The MongoDB collection editor, the query builder, the console calls and the server tab against a real server.
 * [version] is the start of the server version.
 */
fun checkMongoEditor(session: DataSession, version: String = "8.") {
  session.execute("use shop")
  val data = MongoCollectionData(session, "shop", "people")
  assertTrue(data.insert("{name: 'ada', age: 36, address: {city: 'London'}}")!!.isObjectId)
  assertEquals(BsonString("b"), data.insert("{_id: 'b', name: 'bob', age: 25}"))
  for (i in 3..7) data.insert("{name: 'p$i', age: ${i * 10}}")

  // Filter, sort and pages with the total count.
  val query = MongoQuery(filter = "{age: {\$gte: 30}}", sort = "{age: -1}")
  val first = data.page(query, 0, 2)
  assertEquals(6L, first.total)
  assertEquals(listOf(70, 60), first.documents.map { it.getInt32("age").value })
  assertEquals(listOf(50, 40), data.page(query, 2, 2).documents.map { it.getInt32("age").value })
  val editable = data.table(first, editable = true)
  assertEquals(listOf("_id"), editable.editTarget!!.keyColumns)
  assertTrue(editable.editTarget.canInsert)
  assertNull(data.table(first, editable = false).editTarget)
  // A projection without the _id cannot change.
  val names = data.page(MongoQuery(sort = "{name: 1}", projection = "{name: 1, _id: 0}"), 0, 100)
  assertEquals(listOf("name"), data.table(names, true).columns)
  assertNull(data.table(names, true).editTarget)
  assertTrue(runCatching { data.page(MongoQuery(filter = "{age: "), 0, 10) }.isFailure)

  // The document panel replaces a document; the _id cannot change.
  data.replace(BsonString("b"), "{name: 'bob', age: 26, tags: ['x']}")
  assertEquals("26", table(session, "db.people.findOne({_id: 'b'})").rows.single()[2])
  assertTrue(runCatching { data.replace(BsonString("b"), "{_id: 'z', name: 'bob'}") }.isFailure)

  // A new grid row goes in with applyEdits; the delete takes the selected ids.
  val target = data.table(data.page(MongoQuery(filter = "{_id: 'b'}"), 0, 10), true).editTarget!!
  session.applyEdits(target, listOf(RowEdit.Insert(mapOf("_id" to "c", "name" to "carl", "age" to "41"))))
  assertEquals(41, data.page(MongoQuery(filter = "{_id: 'c'}"), 0, 1).documents.single().getInt32("age").value)
  assertEquals(8L, data.page(MongoQuery(), 0, 1).total)
  assertEquals(2L, data.delete(listOf(BsonString("b"), BsonString("c"))))
  assertTrue("address.city" in data.fields())

  // A changed cell and a saved document keep the types of the fields.
  data.insert("{_id: '7', zip: '01234', big: NumberLong(5), at: ISODate('2026-03-04T10:20:30Z'), o: {n: NumberLong(1)}}")
  val typed = MongoQuery(filter = "{_id: '7'}")
  val model = ResultTableModel().apply { set(data.table(data.page(typed, 0, 1), true)) }
  fun set(field: String, text: String) = model.setValueAt(text, 0, model.table!!.columns.indexOf(field))
  set("zip", "12345")
  set("big", "6")
  set("at", "2026-03-05 00:00:00")
  set("o", "{\"n\": 2}")
  session.applyEdits(model.table!!.editTarget!!, model.edits())
  val changed = BsonDocument.parse("{_id: '7', zip: '12345', big: NumberLong(6), at: ISODate('2026-03-05T00:00:00Z'), o: {n: NumberLong(2)}}")
  assertEquals(changed, data.page(typed, 0, 1).documents.single())
  data.replace(BsonString("7"), MongoJson.pretty(changed))
  assertEquals(changed, data.page(typed, 0, 1).documents.single())
  // A bad value writes nothing, also not the good change before it.
  val table = model.table!!
  val good = RowEdit.Update(mapOf("_id" to "7"), mapOf("zip" to "1"), model.edits().single().types)
  assertTrue(runCatching { session.applyEdits(table.editTarget!!, listOf(good, good.copy(changes = mapOf("big" to "x")))) }.isFailure)
  assertEquals(changed, data.page(typed, 0, 1).documents.single())
  assertEquals(1L, data.delete(listOf(BsonString("7"))))

  // The filter of the query builder runs on the server.
  val built = MongoFilterBuilder.build(listOf(Condition("age", Operator.GT, "45"), Condition("name", Operator.REGEX, "^p")))
  assertEquals(listOf("p5", "p6", "p7"), data.page(MongoQuery(filter = built, sort = "{age: 1}"), 0, 100).documents.map { it.getString("name").value })

  // The mongosh calls of the console.
  assertTrue(table(session, "show collections").rows.any { it[0] == "people" })
  assertTrue(table(session, "db.getCollectionNames()").rows.any { it[0] == "people" })
  assertTrue(table(session, "show dbs").rows.any { it[0] == "shop" })
  assertEquals("3", message(session, "db.people.find({age: {\$gt: 45}}).count()"))
  assertEquals(6, table(session, "db.people.find({}).sort({age: 1}).forEach(printjson)").rows.size)
  assertEquals("6", message(session, "print(db.people.countDocuments({}))"))
  assertEquals("hello", message(session, "print('hello')"))
  assertEquals("36", table(session, "db.people.findOneAndUpdate({name: 'ada'}, {\$set: {age: 37}})").rows.single()[2])
  assertEquals("3 documents matched, 3 changed", message(session, "db.people.updateMany({age: {\$gte: 50}}, {\$inc: {age: 1}})"))
  assertEquals("1 documents deleted", message(session, "db.people.deleteMany({name: 'p3'})"))
  assertEquals("5", table(session, "db.people.aggregate([{\$match: {age: {\$gt: 0}}}, {\$count: 'n'}])").rows.single()[0])
  assertEquals(1, table(session, "db.people.getIndexes()").rows.size)
  assertEquals("shop", message(session, "db.getName()"))
  assertEquals("The collection \"logs\" is created.", message(session, "db.createCollection('logs')"))
  assertEquals("The collection \"logs\" is dropped.", message(session, "db.logs.drop()"))
  assertTrue(table(session, "db.adminCommand({listDatabases: 1})").columns.contains("databases"))
  assertTrue(message(session, "db.version()").startsWith(version))

  // The server tab: the users of all databases and the running operations.
  val server = MongoServerData(session)
  val users = server.users()
  assertEquals(MongoServerData.USER_COLUMNS, users.columns)
  assertTrue(users.rows.any { it[0] == "root" && it[1] == "admin" && it[2]!!.contains("root@admin") })
  val operations = server.operations(all = true)
  assertEquals(MongoServerData.OPERATION_COLUMNS, operations.columns)
  assertTrue(operations.rows.isNotEmpty())
  // A kill of an operation that does not run is not an error.
  server.kill("987654")
  assertTrue(table(session, "db.currentOp()").columns.isNotEmpty())
}

/** The Kafka produce dialog, the message browser and the consumer group view against a real broker. */
fun checkKafkaEditors(session: DataSession, commit: (group: String, partition: TopicPartition, offset: Long) -> Unit) {
  session.execute("create-topic events --partitions 2")
  val kafka = KafkaData(session)
  assertEquals(listOf(0, 1), kafka.partitions("events"))
  val sent = (1..4).map { kafka.produce(KafkaMessage("events", "{\"n\": $it}", "k$it", listOf("source" to "dialog", "trace" to "t$it"), partition = 1)) }
  assertEquals(listOf(1 to 0L, 1 to 1L, 1 to 2L, 1 to 3L), sent)

  val all = DockerSupport.retry(30) { kafka.browse(KafkaBrowse("events", KafkaStart.BEGINNING, 100)).also { check(it.rows.size == 4) } }
  assertEquals(listOf("k1", "k2", "k3", "k4"), all.rows.map { it[3] })
  assertEquals("source=dialog, trace=t1", all.rows[0][5])
  assertEquals(listOf("{\"n\": 3}", "{\"n\": 4}"), kafka.browse(KafkaBrowse("events", KafkaStart.LATEST, 2)).rows.map { it[4] })
  assertEquals(listOf("2", "3"), kafka.browse(KafkaBrowse("events", KafkaStart.OFFSET, 10, partition = 1, offset = 2)).rows.map { it[1] })
  val hourAgo = Instant.now().minusSeconds(3600).toString()
  assertEquals(4, kafka.browse(KafkaBrowse("events", KafkaStart.TIMESTAMP, 10, timestamp = hourAgo)).rows.size)
  val later = Instant.now().plusSeconds(3600).toString()
  assertEquals(0, kafka.browse(KafkaBrowse("events", KafkaStart.TIMESTAMP, 10, timestamp = later)).rows.size)
  assertEquals(0, kafka.browse(KafkaBrowse("events", KafkaStart.BEGINNING, 10, partition = 0)).rows.size)

  // A group with a committed offset and no members.
  commit("audit", TopicPartition("events", 1), 1)
  val group = kafka.group("audit")
  assertTrue(group.members.isEmpty())
  assertEquals(listOf(listOf("events", "1", "1", "4", "3")), group.lag)

  // Reset to the end, to the start of the topic, to an offset and to a time.
  val latest = kafka.resetPlan("audit", ResetTarget.LATEST, null, null, null)
  assertEquals(listOf(Triple(1, 1L, 4L)), latest.map { Triple(it.partition.partition(), it.current, it.target) })
  kafka.reset("audit", latest)
  assertEquals("0", kafka.group("audit").lag.single()[4])
  val earliest = kafka.resetPlan("audit", ResetTarget.EARLIEST, null, "events", null)
  assertEquals(listOf(Triple(0, null, 0L), Triple(1, 4L, 0L)), earliest.map { Triple(it.partition.partition(), it.current, it.target) })
  kafka.reset("audit", earliest)
  assertEquals(listOf("0", "4"), kafka.group("audit").lag.map { it[4] })
  // An offset after the end goes to the end.
  assertEquals(4L, kafka.resetPlan("audit", ResetTarget.OFFSET, 10, "events", 1).single().target)
  assertEquals(0L, kafka.resetPlan("audit", ResetTarget.TIMESTAMP, 0, "events", 1).single().target)
  assertEquals(4L, kafka.resetPlan("audit", ResetTarget.TIMESTAMP, Instant.now().plusSeconds(3600).toEpochMilli(), "events", 1).single().target)
  assertTrue(runCatching { kafka.resetPlan("nobody", ResetTarget.LATEST, null, null, null) }.isFailure)
  session.execute("delete-topic events")
}

/** A changed cell gets the type of the mapping, and the check finds the bad values before the write. */
private fun checkElasticTypes(session: DataSession) {
  ElasticIndexData.createIndex(session, "typed", ElasticIndexData.createBody("{\"number_of_replicas\": 0}",
    """{"properties": {"zip": {"type": "keyword"}, "n": {"type": "integer"}, "at": {"type": "date"}, "ok": {"type": "boolean"}, "o": {"properties": {"a": {"type": "long"}, "b": {"type": "long"}}}}}"""))
  try {
    val data = ElasticIndexData(session, "typed")
    data.save("a", """{"zip": "01234", "n": 1, "at": "2026-03-04T10:20:30Z", "ok": true, "o": {"a": 1, "b": 2}}""")
    data.save("b", """{"zip": ["1", "2"], "n": [1, 2]}""")
    val model = ResultTableModel().apply { set(data.search("", "[{\"_doc\": \"asc\"}]", 0, 10).table) }
    val columns = model.table!!.columns
    fun set(row: Int, field: String, text: String) = model.setValueAt(text, row, columns.indexOf(field))
    set(0, "n", "1.5")
    set(0, "at", "noon")
    set(1, "n", "[1, \"x\"]")
    assertEquals(3, model.errors().size)
    model.revert()
    set(0, "zip", "12345")
    set(0, "n", "7")
    set(0, "at", "2026-03-05 11:00:00+3")
    set(0, "ok", "false")
    set(0, "o", "{\"a\": 5}")
    set(1, "zip", "[\"1\", \"3\"]")
    assertEquals(emptyList<Any>(), model.errors())
    session.applyEdits(model.table!!.editTarget!!, model.edits())
    fun source(id: String) = com.google.gson.JsonParser.parseString(data.document(id))
    // The object has no "b" now: the write replaces the object and does not merge it.
    assertEquals(com.google.gson.JsonParser.parseString("""{"zip": "12345", "n": 7, "at": "2026-03-05T11:00:00+03:00", "ok": false, "o": {"a": 5}}"""), source("a"))
    assertEquals(com.google.gson.JsonParser.parseString("""{"zip": ["1", "3"], "n": [1, 2]}"""), source("b"))
    // A new row uses the types of the mapping.
    session.applyEdits(model.table!!.editTarget!!, listOf(RowEdit.Insert(mapOf("_id" to "c", "zip" to "99", "n" to "3"))))
    assertEquals(com.google.gson.JsonParser.parseString("""{"zip": "99", "n": 3}"""), source("c"))
  }
  finally {
    ElasticIndexData.deleteIndex(session, "typed")
  }
}

/** The Elasticsearch index editor and the index management against a real server. */
fun checkElasticEditors(session: DataSession) {
  ElasticIndexData.createIndex(session, "people", ElasticIndexData.createBody(
    "{\"number_of_shards\": 1, \"number_of_replicas\": 0}",
    "{\"properties\": {\"name\": {\"type\": \"keyword\"}, \"age\": {\"type\": \"integer\"}}}",
  ))
  assertTrue(session.children(null).any { it.name == "people" })
  val data = ElasticIndexData(session, "people")
  assertTrue(data.save(null, "{\"name\": \"ada\", \"age\": 36}").isNotEmpty())
  assertEquals("b", data.save("b", "{\"name\": \"bob\", \"age\": 25}"))
  for (i in 3..7) data.save("p$i", "{\"name\": \"p$i\", \"age\": ${i * 10}}")

  // Query DSL, sort and pages with the total count.
  val first = data.search("{\"range\": {\"age\": {\"gte\": 30}}}", "[{\"age\": \"desc\"}]", 0, 2)
  assertEquals(6L, first.total)
  assertEquals(listOf("p7", "p6"), first.ids)
  assertEquals(70, first.sources[0].get("age").asInt)
  assertEquals(listOf("p5", "p4"), data.search("{\"range\": {\"age\": {\"gte\": 30}}}", "[{\"age\": \"desc\"}]", 2, 2).ids)
  assertEquals(listOf("b"), data.search("{\"query\": {\"term\": {\"name\": \"bob\"}}}", "", 0, 10).ids)
  assertEquals(7L, data.search("", "", 0, 1).total)
  assertTrue(runCatching { data.search("{\"bad\": {}}", "", 0, 10) }.isFailure)

  // The document panel and the grid.
  assertTrue(data.document("b").contains("\"bob\""))
  data.save("b", "{\"name\": \"bob\", \"age\": 26}")
  assertEquals(26, data.search("{\"term\": {\"name\": \"bob\"}}", "", 0, 1).sources.single().get("age").asInt)
  val target = first.table.editTarget!!
  assertTrue(target.canInsert)
  session.applyEdits(target, listOf(RowEdit.Insert(mapOf("_id" to "c", "name" to "carl", "age" to "41"))))
  assertEquals(41, data.search("{\"ids\": {\"values\": [\"c\"]}}", "", 0, 1).sources.single().get("age").asInt)
  data.delete(listOf("b", "c"))
  assertEquals(6L, data.search("", "", 0, 1).total)
  checkElasticTypes(session)

  // Mapping, settings and aliases.
  assertTrue(data.mapping().contains("\"age\""))
  data.putMapping("{\"properties\": {\"city\": {\"type\": \"keyword\"}}}")
  assertTrue(data.mapping().contains("\"city\""))
  assertTrue(data.settings().contains("\"number_of_shards\": \"1\""))
  data.putSettings("{\"index\": {\"number_of_replicas\": 0}}")
  data.addAlias("humans")
  assertEquals(listOf("humans"), data.aliases())
  assertTrue("humans" to "people" in ElasticIndexData.allAliases(session))
  assertEquals(1, data.search("{\"term\": {\"name\": \"ada\"}}", "", 0, 10).ids.size)
  data.removeAlias("humans")
  assertEquals(emptyList<String>(), data.aliases())

  ElasticIndexData.deleteIndex(session, "people")
  assertTrue(session.children(null).none { it.name == "people" })
}
