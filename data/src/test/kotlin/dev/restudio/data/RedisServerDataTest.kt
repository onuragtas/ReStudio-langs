package dev.restudio.data

import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.WriteDecision
import dev.restudio.data.model.WriteGuard
import dev.restudio.data.redis.RedisKeyData
import dev.restudio.data.redis.RedisKeyMemory
import dev.restudio.data.redis.RedisServerData
import junit.framework.TestCase

/** The parsers of the Redis server editor, the RedisJSON commands and the read-only rules of Redis. */
class RedisServerDataTest : TestCase() {
  private val info = """
    # Server
    redis_version:8.0.2
    redis_mode:standalone
    uptime_in_seconds:3600

    # Clients
    connected_clients:3

    # Memory
    used_memory_human:1.10M

    # Keyspace
    db0:keys=5,expires=1,avg_ttl=0,subexpiry=0
    db3:keys=2,expires=0,avg_ttl=0,subexpiry=0
    db4:keys=0,expires=0,avg_ttl=0
  """.trimIndent().replace("\n", "\r\n")

  fun `test INFO sections and summary`() {
    val entries = RedisServerData.parseInfo(info)
    assertEquals("server", entries.first().section)
    assertEquals("8.0.2", entries.single { it.name == "redis_version" }.value)
    assertEquals("keyspace", entries.single { it.name == "db3" }.section)
    val summary = RedisServerData.summary(entries).toMap()
    assertEquals("3", summary["connected_clients"])
    assertEquals("1.10M", summary["used_memory_human"])
    assertEquals("7", summary["keys"])
    assertFalse("maxmemory_human" in summary)
  }

  fun `test keyspace keeps the databases with keys`() {
    assertEquals(mapOf(0 to 5L, 3 to 2L), RedisServerData.keyspace(info))
    assertEquals(emptyMap<Int, Long>(), RedisServerData.keyspace("# Keyspace\r\n"))
  }

  fun `test slow log entries`() {
    val reply = listOf(
      listOf(14L, 1_700_000_000L, 25L, listOf("SET".toByteArray(), "a b".toByteArray(), "1".toByteArray()), "127.0.0.1:5000".toByteArray(), "app".toByteArray()),
      // Redis before 4.0 gives no client and no name.
      listOf(13L, 1_699_999_999L, 7L, listOf("PING".toByteArray())),
    )
    val entries = RedisServerData.parseSlowlog(reply)
    assertEquals(listOf(14L, 13L), entries.map { it.id })
    assertEquals("SET \"a b\" 1", entries[0].command)
    assertEquals("127.0.0.1:5000", entries[0].client)
    assertEquals("app", entries[0].clientName)
    assertEquals(25L, entries[0].micros)
    assertEquals("", entries[1].client)
  }

  fun `test client list`() {
    val text = "id=5 addr=127.0.0.1:50000 laddr=127.0.0.1:6379 name= age=10 idle=0 db=0 cmd=client|list\n" +
               "id=9 addr=10.0.0.2:4000 name=worker age=3 idle=3 db=2 cmd=blpop\n"
    val clients = RedisServerData.parseClients(text)
    assertEquals(listOf("5", "9"), clients.map { it["id"] })
    assertEquals("", clients[0]["name"])
    assertEquals("client|list", clients[0]["cmd"])
    assertEquals("worker", clients[1]["name"])
  }

  fun `test memory report and prefixes`() {
    assertEquals("user:", RedisServerData.prefix("user:42:name", 1))
    assertEquals("user:42:", RedisServerData.prefix("user:42:name", 2))
    assertEquals("", RedisServerData.prefix("user:42:name", 3))
    assertEquals("", RedisServerData.prefix("plain", 1))
    val keys = listOf(
      RedisKeyMemory("user:1", "hash", 100), RedisKeyMemory("user:2", "hash", 300),
      RedisKeyMemory("cache:x", "string", 1000), RedisKeyMemory("plain", "string", 50),
    )
    val report = RedisServerData.report(keys, truncated = true, top = 2, depth = 1)
    assertEquals(listOf("cache:x", "user:2"), report.biggest.map { it.key })
    assertEquals(listOf(Triple("cache:", 1, 1000L), Triple("user:", 2, 400L), Triple("", 1, 50L)),
                 report.prefixes.map { Triple(it.prefix, it.keys, it.memory) })
    assertEquals(4, report.scanned)
    assertFalse(report.complete)
  }

  fun `test RedisJSON commands`() {
    val args = RedisKeyData.jsonSet("doc:1", "{\"a\": 1}".toByteArray())
    assertEquals(listOf("JSON.SET", "doc:1", "$"), args.take(3))
    assertEquals("{\"a\": 1}", String(args[3] as ByteArray))
    assertTrue("ReJSON-RL" in RedisKeyData.VALUE_TYPES)
  }

  fun `test read-only Redis commands`() {
    val readOnly = ConnectionConfig().apply { this.readOnly = true }
    for (write in listOf("JSON.SET doc $ 1", "PUBLISH news hi", "CLIENT KILL ID 5", "SLOWLOG RESET", "SET a 1", "FLUSHDB", "CONFIG SET maxmemory 1")) {
      assertEquals(write, WriteDecision.DENY, WriteGuard.decide(readOnly, "redis", write))
    }
    for (read in listOf("INFO", "JSON.GET doc", "GET a", "SCAN 0", "MEMORY USAGE a", "CLIENT LIST", "slowlog get 10", "CONFIG GET maxmemory", "PUBSUB CHANNELS")) {
      assertEquals(read, WriteDecision.ALLOW, WriteGuard.decide(readOnly, "redis", read))
    }
  }
}
