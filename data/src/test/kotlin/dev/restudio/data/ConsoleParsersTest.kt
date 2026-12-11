package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.model.StatementSplitter
import dev.restudio.data.mongo.MongoCommand
import dev.restudio.data.redis.RedisCommandLine

class ConsoleParsersTest : BasePlatformTestCase() {
  fun `test splits a redis command line like redis-cli`() {
    assertEquals(listOf("SET", "user:1", "Ada Lovelace", "it's"), RedisCommandLine.parse("SET user:1 \"Ada Lovelace\" 'it\\'s'"))
    assertEquals(listOf("HSET", "h", "f", "a\nb"), RedisCommandLine.parse("  HSET h f \"a\\nb\"  "))
    assertEquals(listOf("GET", ""), RedisCommandLine.parse("GET \"\""))
    assertEquals("\"a b\"", RedisCommandLine.quote("a b"))
    assertEquals("user:1", RedisCommandLine.quote("user:1"))
  }

  fun `test a redis console runs one line`() {
    val text = "SET a 1\n\n# comment\nGET a\n"
    assertEquals("GET a", StatementSplitter.at(text, text.indexOf("GET") + 2, linePerStatement = true)!!.substring(text))
    assertEquals("SET a 1", StatementSplitter.at(text, 0, linePerStatement = true)!!.substring(text))
  }

  fun `test parses mongosh calls`() {
    val find = MongoCommand.parse("db.orders.find({status: 'paid', total: {\$gt: 10}}, {_id: 0}).sort({total: -1}).limit(5);")
      as MongoCommand.CollectionCall
    assertEquals("orders", find.collection)
    assertEquals("find", find.method)
    assertEquals("paid", find.args[0].asDocument().getString("status").value)
    assertEquals(10, find.args[0].asDocument().getDocument("total").getInt32("\$gt").value)
    assertEquals(-1, find.modifiers.getValue("sort").asDocument().getInt32("total").value)
    assertEquals(5, find.modifiers.getValue("limit").asNumber().intValue())

    val aggregate = MongoCommand.parse("db.getCollection(\"my-orders\").aggregate([{\$match: {a: 1}}, {\$group: {_id: '\$b'}}])")
      as MongoCommand.CollectionCall
    assertEquals("my-orders", aggregate.collection)
    assertEquals(2, aggregate.args[0].asArray().size)

    assertEquals(MongoCommand.Use("shop"), MongoCommand.parse("use shop"))
    assertTrue(MongoCommand.parse("db.runCommand({ping: 1})") is MongoCommand.RunCommand)
    assertEquals("db.getCollection(\"my-orders\")", MongoCommand.collectionRef("my-orders"))
    assertEquals("db.orders", MongoCommand.collectionRef("orders"))
  }

  fun `test reports a mongosh syntax error`() {
    val error = runCatching { MongoCommand.parse("db.orders.find({a: 1}") }.exceptionOrNull()
    assertTrue(error?.message, error?.message?.startsWith("Syntax error") == true)
  }
}
