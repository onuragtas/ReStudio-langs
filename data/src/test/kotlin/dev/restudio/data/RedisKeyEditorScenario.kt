package dev.restudio.data

import dev.restudio.data.api.DataSession
import dev.restudio.data.redis.RedisKeyData
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertNull
import junit.framework.TestCase.assertTrue

/** The data of the Redis key editor against a real server: binary values, pages, and the edits of each type. */
fun checkKeyEditor(session: DataSession) {
  // A binary string keeps its bytes, and the edit keeps the TTL.
  val binary = byteArrayOf(0, -1, 10, -128)
  session.command(listOf("SET", "ed:bin", binary, "EX", "500"))
  val bin = RedisKeyData(session, "ed:bin")
  assertEquals(binary.toList(), bin.string().toList())
  bin.info().let { assertEquals("string", it.type); assertEquals(4L, it.size); assertTrue(it.ttl in 1..500) }
  bin.setString("Ğü 😀".toByteArray())
  assertEquals("Ğü 😀", String(bin.string()))
  assertTrue(bin.info().ttl > 0)

  // A hash of 450 fields comes in pages; the filter goes to the server.
  val hash = RedisKeyData(session, "ed:hash")
  session.command(listOf("HSET", "ed:hash") + (1..450).flatMap { listOf("f$it", "v$it") })
  val all = mutableListOf<String>()
  var cursor: String? = "0"
  while (cursor != null) {
    val page = hash.page("hash", cursor, null)
    all += page.items.map { it.id!! }
    cursor = page.next
  }
  assertEquals((1..450).map { "f$it" }.toSet(), all.toSet())
  val matched = generateSequence(hash.page("hash", "0", "f44*", 1000)) { p -> p.next?.let { hash.page("hash", it, "f44*", 1000) } }
    .flatMap { it.items }.map { it.id }.toSet()
  assertEquals(setOf("f44", "f440", "f441", "f442", "f443", "f444", "f445", "f446", "f447", "f448", "f449"), matched)
  hash.hashSet("f1", "yeni".toByteArray())
  hash.hashRenameField("f1", "first")
  assertTrue(runCatching { hash.hashRenameField("f2", "first") }.isFailure)
  hash.hashDelete("f3")
  assertEquals(449L, hash.info().size)
  assertEquals("yeni", RedisKeyData.text(session.command(listOf("HGET", "ed:hash", "first"))))

  // A list: pages by index, set, delete by index, push.
  val list = RedisKeyData(session, "ed:list")
  session.command(listOf("RPUSH", "ed:list") + (0 until 250).map { "i$it" })
  val second = list.page("list", "200", null)
  assertEquals("200", second.items.first().id)
  assertNull(second.next)
  list.listSet(1, "one".toByteArray())
  list.listDelete(0)
  list.listPush("head".toByteArray(), head = true)
  assertEquals(listOf("head", "one", "i2"), list.page("list", "0", null, 3).items.map { String(it.value) })

  // A set and a sorted set: replace keeps the size.
  val set = RedisKeyData(session, "ed:set")
  set.setAdd("a".toByteArray()); set.setAdd("b".toByteArray())
  set.setReplace("a".toByteArray(), "c".toByteArray())
  assertEquals(setOf("b", "c"), set.page("set", "0", null).items.map { String(it.value) }.toSet())
  val zset = RedisKeyData(session, "ed:zset")
  zset.zsetAdd("ada".toByteArray(), "1.5")
  zset.zsetReplace("ada".toByteArray(), "grace".toByteArray(), "2")
  assertEquals(listOf("grace" to "2"), zset.page("zset", "0", null).items.map { String(it.value) to it.score })
  assertTrue(runCatching { zset.zsetAdd("x".toByteArray(), "high") }.isFailure)

  // A stream: add, pages after the last ID, delete.
  val stream = RedisKeyData(session, "ed:stream")
  val ids = (1..5).map { stream.streamAdd(listOf("n" to it.toString().toByteArray(), "city" to "İzmir".toByteArray())) }
  val first = stream.page("stream", "0", null, 3)
  assertEquals(ids.take(3), first.items.map { it.id })
  assertEquals(listOf("n" to "1", "city" to "İzmir"), first.items[0].fields.map { it.first to String(it.second) })
  assertEquals(ids.drop(3), stream.page("stream", first.next!!, null, 3).items.map { it.id })
  stream.streamDelete(ids[0])
  assertEquals(4L, stream.info().size)

  // The key itself: rename, TTL, delete.
  hash.rename("ed:hash2")
  assertTrue(runCatching { RedisKeyData(session, "ed:list").rename("ed:set") }.isFailure)
  val renamed = RedisKeyData(session, "ed:hash2")
  renamed.ttl(100)
  assertTrue(renamed.info().ttl in 1..100)
  renamed.ttl(null)
  assertEquals(-1L, renamed.info().ttl)
  assertTrue(renamed.info().memory!! > 0)
  for (key in listOf("ed:bin", "ed:hash2", "ed:list", "ed:set", "ed:zset", "ed:stream")) RedisKeyData(session, key).delete()
  assertTrue(runCatching { renamed.info() }.isFailure)
}
