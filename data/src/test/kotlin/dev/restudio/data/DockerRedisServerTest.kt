package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnector
import dev.restudio.data.model.DataKind
import dev.restudio.data.redis.RedisKeyData
import dev.restudio.data.redis.RedisMessage
import dev.restudio.data.redis.RedisServerData
import dev.restudio.data.redis.RedisSession
import dev.restudio.data.redis.RedisSubscriber
import dev.restudio.data.redis.inDatabase
import dev.restudio.data.redis.redis
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The Redis server editor against a real Redis 8 server in Docker: the database nodes of the tree, `INFO`, the slow
 * log, the clients, the memory analysis, a Pub/Sub round trip and a RedisJSON key. The `redis:8` image has the JSON
 * module.
 *
 * It runs only with `-Prestudio.data.docker=true`. It starts its container itself and removes it at the end.
 */
class DockerRedisServerTest : BasePlatformTestCase() {
  private val enabled = System.getProperty("restudio.data.docker") == "true"

  fun `test Redis server screens`() {
    if (!enabled) return
    val name = "restudio-data-test-redis-server"
    val port = DockerSupport.freePort()
    DockerSupport.cleanup(listOf(name)) {
      DockerSupport.docker("run", "-d", "--name", name, "-p", "127.0.0.1:$port:6379", "redis:8")
      DockerSupport.waitForPort(port)
      val config = ConnectionConfig().apply { kind = DataKind.REDIS; host = "127.0.0.1"; this.port = port }
      val session = DockerSupport.retry { DataConnector.connect(config, null, null) }
      session.use {
        databases(session)
        serverScreens(config, session)
        pubSub(config, session)
        json(session)
        mcp(session)
      }
    }
  }

  /** The MCP tools find keys with SCAN and read each type of key in pages, also in another database. */
  private fun mcp(session: DataSession) {
    fun call(name: String, json: String) =
      dev.restudio.data.ai.mcp.McpStoreTools.call(name, session, com.google.gson.JsonParser.parseString(json).asJsonObject).asJsonObject
    session.command(listOf("SET", "mcp:text", "x".repeat(3000)))
    session.command(listOf("EXPIRE", "mcp:text", "600"))
    for (i in 1..30) session.command(listOf("RPUSH", "mcp:list", "item$i"))
    session.command(listOf("HSET", "mcp:hash", "a", "1", "b", "2"))
    session.command(listOf("XADD", "mcp:stream", "*", "event", "paid", "order", "7"))
    val keys = call("redis_scan_keys", """{"pattern":"mcp:*"}""").getAsJsonArray("keys").map { it.asJsonObject }
    assertEquals(setOf("mcp:text", "mcp:list", "mcp:hash", "mcp:stream"), keys.map { it.get("key").asString }.toSet())
    assertEquals("list", keys.single { it.get("key").asString == "mcp:list" }.get("type").asString)
    assertTrue(call("redis_scan_keys", """{"pattern":"mcp:*","limit":2}""").get("truncated").asBoolean)

    val text = call("redis_read_key", """{"key":"mcp:text"}""")
    assertTrue(text.get("ttl").asLong in 1..600)
    assertTrue(text.get("value").asString.endsWith("[1000 more characters]"))
    assertEquals(3000, call("redis_read_key", """{"key":"mcp:text","full_values":true}""").get("value").asString.length)
    val list = call("redis_read_key", """{"key":"mcp:list","limit":20}""")
    assertEquals(30L, list.get("size").asLong)
    assertEquals(20, list.getAsJsonArray("items").size())
    val rest = call("redis_read_key", """{"key":"mcp:list","limit":20,"cursor":"${list.get("cursor").asString}"}""")
    assertEquals("item30", rest.getAsJsonArray("items").last().asJsonObject.get("value").asString)
    val hash = call("redis_read_key", """{"key":"mcp:hash"}""").getAsJsonArray("items").associate { it.asJsonObject.get("id").asString to it.asJsonObject.get("value").asString }
    assertEquals(mapOf("a" to "1", "b" to "2"), hash)
    val entry = call("redis_read_key", """{"key":"mcp:stream"}""").getAsJsonArray("items")[0].asJsonObject.getAsJsonObject("fields")
    assertEquals("paid", entry.get("event").asString)
    session.inDatabase(3).command(listOf("HSET", "mcp:db3", "f", "v3"))
    assertEquals("v3", call("redis_read_key", """{"key":"mcp:db3","database":3}""").getAsJsonArray("items")[0].asJsonObject.get("value").asString)
    assertTrue(runCatching { call("redis_read_key", """{"key":"mcp:none"}""") }.exceptionOrNull() is dev.restudio.data.ai.mcp.McpToolError)
  }

  /** A key in a database other than the connection database makes the tree show one node for each database with keys. */
  private fun databases(session: DataSession) {
    session.command(listOf("SET", "only:zero", "0"))
    assertEquals(listOf(NodeKind.FOLDER), session.children(null).map { it.kind })
    val db2 = session.inDatabase(2)
    db2.command(listOf("HSET", "other:hash", "f", "v"))
    db2.command(listOf("SET", "lonely", "x"))
    val top = session.children(null)
    assertEquals(listOf("db0", "db2"), top.map { it.name })
    assertTrue(top.all { it.kind == NodeKind.DATABASE })
    assertEquals("1 key, connection database", top[0].detail)
    assertEquals("2 keys", top[1].detail)
    assertEquals(listOf("only"), session.children(top[0]).map { it.name })
    val inTwo = session.children(top[1])
    assertEquals(listOf("other", "lonely"), inTwo.map { it.name })
    // The nodes of another database carry its number, so the editor and the actions use that database.
    assertTrue(inTwo.all { it.path[RedisSession.DB] == "2" })
    val hash = session.children(inTwo[0]).single()
    assertEquals("other:hash" to "2", hash.path[RedisSession.KEY] to hash.path[RedisSession.DB])
    assertEquals(listOf("hash"), session.children(inTwo[0], "other:*").map { it.name })
    val data = RedisKeyData(session.inDatabase(hash.path.getValue(RedisSession.DB).toInt()), "other:hash")
    assertEquals("hash", data.info().type)
    assertEquals("none", RedisKeyData.text(session.command(listOf("TYPE", "other:hash"))))
    TreeWalk.check(session)
    // The databases of the tree do not change the database of the console.
    assertEquals("0", RedisKeyData.text(session.command(listOf("GET", "only:zero"))))
    db2.command(listOf("FLUSHDB"))
    assertEquals(listOf(NodeKind.FOLDER), session.children(null).map { it.kind })
    session.command(listOf("DEL", "only:zero"))
  }

  private fun serverScreens(config: ConnectionConfig, session: DataSession) {
    val info = RedisServerData.info(session)
    val summary = RedisServerData.summary(info).toMap()
    assertTrue(summary["redis_version"]!!.startsWith("8."))
    assertEquals("standalone", summary["redis_mode"])
    assertNotNull(summary["used_memory_human"])

    // Each command goes to the slow log with a limit of 0 microseconds.
    session.command(listOf("CONFIG", "SET", "slowlog-log-slower-than", "0"), keyIndex = 0)
    session.command(listOf("SET", "slow:key", "value"))
    val slow = RedisServerData.slowlog(session, 20)
    assertTrue(slow.toString(), slow.any { it.command == "SET slow:key value" })
    assertTrue(slow.all { it.time > 1_600_000_000L })
    session.command(listOf("CONFIG", "SET", "slowlog-log-slower-than", "10000"), keyIndex = 0)

    // A second connection shows in the client list, and a kill closes it.
    DataConnector.connect(config, null, null).use { other ->
      other.command(listOf("CLIENT", "SETNAME", "victim"), keyIndex = 0)
      val victim = RedisServerData.clients(session).single { it["name"] == "victim" }
      assertTrue(RedisServerData.killClient(session, victim.getValue("id")))
      assertTrue(RedisServerData.clients(session).none { it["id"] == victim["id"] })
    }

    // The memory analysis finds the big key first and sums the prefixes.
    session.command(listOf("SET", "big:blob", "x".repeat(100_000)))
    for (i in 1..50) session.command(listOf("HSET", "user:$i", "name", "n$i"))
    val report = RedisServerData.memory(session.redis()!!, sample = 1000, top = 10)
    assertEquals("big:blob", report.biggest.first().key)
    assertTrue(report.biggest.first().memory >= 100_000)
    assertTrue(report.complete)
    val users = report.prefixes.single { it.prefix == "user:" }
    assertEquals(50, users.keys)
    assertTrue(users.memory > 0)
    assertEquals("big:", report.prefixes.first().prefix)
    val sampled = RedisServerData.memory(session.redis()!!, sample = 10)
    assertFalse(sampled.complete)
    session.command(listOf("FLUSHDB"), keyIndex = 0)
  }

  /** A subscriber on its own session gets a published message. After the stop, nobody gets a message. */
  private fun pubSub(config: ConnectionConfig, session: DataSession) {
    val messages = CopyOnWriteArrayList<RedisMessage>()
    val ends = CopyOnWriteArrayList<Throwable?>()
    val subscriber = RedisSubscriber(DataConnector.connect(config, null, null), { messages += it }) { ends += it }
    subscriber.start(listOf("news.*"))
    assertTrue(subscriber.awaitSubscribed(10_000))
    assertEquals(1L, RedisServerData.publish(session, "news.tech", "Ğüş hello"))
    assertEquals(0L, RedisServerData.publish(session, "sport", "ignored"))
    val end = System.currentTimeMillis() + 5_000
    while (messages.isEmpty() && System.currentTimeMillis() < end) Thread.sleep(50)
    assertEquals(listOf(Triple("news.*", "news.tech", "Ğüş hello")), messages.map { Triple(it.pattern, it.channel, it.message) })
    subscriber.stop()
    assertEquals(listOf<Throwable?>(null), ends)
    assertEquals(0L, RedisServerData.publish(session, "news.tech", "after stop"))
  }

  /** A RedisJSON key opens in the key editor: the type, the document, a change that keeps the TTL. */
  private fun json(session: DataSession) {
    session.command(listOf("JSON.SET", "doc:1", "$", """{"name":"Ada","tags":["a","b"]}"""))
    session.command(listOf("EXPIRE", "doc:1", "500"))
    val data = RedisKeyData(session, "doc:1")
    val info = data.info()
    assertEquals(RedisSession.JSON_TYPE, info.type)
    assertEquals("""{"name":"Ada","tags":["a","b"]}""", String(data.value(info.type)))
    assertEquals(info.size, data.json().size.toLong())
    data.setValue(info.type, "{\n  \"name\": \"Grace\",\n  \"n\": 2\n}".toByteArray())
    assertEquals("""{"name":"Grace","n":2}""", String(data.json()))
    assertTrue(data.info().ttl in 1..500)
    assertTrue(runCatching { data.setJson("{not json".toByteArray()) }.isFailure)
    val node = session.children(null).single { it.name == "doc" }.let { session.children(it).single() }
    assertEquals(RedisSession.JSON_TYPE, node.path[RedisSession.TYPE])
    assertEquals("JSON.GET doc:1", session.previewQuery(node))
    session.command(listOf("DEL", "doc:1"))
  }
}
