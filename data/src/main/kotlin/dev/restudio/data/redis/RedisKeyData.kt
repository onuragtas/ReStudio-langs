package dev.restudio.data.redis

import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataSession
import java.util.UUID

/** The header of the key editor. [ttl] is in seconds, -1 without expiry. [memory] and [encoding] can be unknown. */
data class RedisKeyInfo(val key: String, val type: String, val ttl: Long, val size: Long, val memory: Long?, val encoding: String?)

/**
 * One item of a collection key. [id] names the item: the field of a hash, the index of a list, the ID of a stream entry.
 * A set and a sorted set have no [id]: the [value] is the member. [score] is the score of a sorted set member.
 * [fields] are the fields of a stream entry.
 */
data class RedisItem(val id: String?, val value: ByteArray, val score: String? = null, val fields: List<Pair<String, ByteArray>> = emptyList()) {
  override fun equals(other: Any?) = other is RedisItem && id == other.id && value.contentEquals(other.value) && score == other.score
  override fun hashCode() = 31 * (id?.hashCode() ?: 0) + value.contentHashCode()
}

/** One page of a collection. [next] is the cursor of the next page, or null after the last page. */
data class RedisPage(val items: List<RedisItem>, val next: String?)

/**
 * Reads and writes one key for the key editor, with [DataSession.command]. The values stay bytes, so a binary value
 * does not change. A large collection loads in pages: `HSCAN`, `SSCAN`, `ZSCAN`, `LRANGE` and `XRANGE`.
 */
class RedisKeyData(private val session: DataSession, val key: String) {
  fun info(): RedisKeyInfo {
    val type = text(run("TYPE", key))
    require(type != "none") { DataBundle.message("redis.key.gone", key) }
    val ttl = run("TTL", key) as Long
    val size = when (type) {
      "string" -> run("STRLEN", key)
      "hash" -> run("HLEN", key)
      "list" -> run("LLEN", key)
      "set" -> run("SCARD", key)
      "zset" -> run("ZCARD", key)
      "stream" -> run("XLEN", key)
      RedisSession.JSON_TYPE -> json().size.toLong()
      else -> 0L
    } as Long
    // MEMORY and OBJECT can be off for the user (ACL) or missing on an old server.
    val memory = runCatching { run("MEMORY", "USAGE", key, keyIndex = 2) as Long? }.getOrNull()
    val encoding = runCatching { text(run("OBJECT", "ENCODING", key, keyIndex = 2)) }.getOrNull()
    return RedisKeyInfo(key, type, ttl, size, memory, encoding)
  }

  fun string(): ByteArray = run("GET", key) as? ByteArray ?: ByteArray(0)

  /** The document of a RedisJSON key, as compact JSON text (`JSON.GET`). */
  fun json(): ByteArray = run("JSON.GET", key) as? ByteArray ?: ByteArray(0)

  /** Replaces the whole document of a RedisJSON key (`JSON.SET key $`). The server checks the JSON. The TTL stays. */
  fun setJson(value: ByteArray) = run(jsonSet(key, value))

  /** The value of a key that shows in the value viewer: a string or a JSON document. */
  fun value(type: String): ByteArray = if (type == RedisSession.JSON_TYPE) json() else string()

  /** Saves the value of a string or a JSON document. */
  fun setValue(type: String, value: ByteArray) = if (type == RedisSession.JSON_TYPE) setJson(value) else setString(value)

  /** The page after [cursor] (`"0"` for the first page). [match] is a glob for hash, set and sorted set members. */
  fun page(type: String, cursor: String, match: String?, count: Int = PAGE): RedisPage = when (type) {
    "hash", "set", "zset" -> {
      val command = mapOf("hash" to "HSCAN", "set" to "SSCAN", "zset" to "ZSCAN").getValue(type)
      val args = mutableListOf<Any>(command, key, cursor)
      if (!match.isNullOrEmpty()) args.addAll(listOf("MATCH", match))
      args.addAll(listOf("COUNT", count.toString()))
      val reply = run(args) as List<*>
      val next = text(reply[0]).takeIf { it != "0" }
      val raw = (reply[1] as List<*>).map { it as ByteArray }
      val items = when (type) {
        "hash" -> raw.chunked(2).map { RedisItem(text(it[0]), it[1]) }
        "zset" -> raw.chunked(2).map { RedisItem(null, it[0], text(it[1])) }
        else -> raw.map { RedisItem(null, it) }
      }
      RedisPage(items, next)
    }
    "list" -> {
      val start = cursor.toLong()
      val raw = (run("LRANGE", key, start.toString(), (start + count - 1).toString()) as List<*>).map { it as ByteArray }
      RedisPage(raw.mapIndexed { i, v -> RedisItem((start + i).toString(), v) }, (start + count).toString().takeIf { raw.size == count })
    }
    "stream" -> {
      // "(" makes the start exclusive (Redis 6.2).
      val start = if (cursor == "0") "-" else "($cursor"
      val entries = (run("XRANGE", key, start, "+", "COUNT", count.toString()) as List<*>).map { entry ->
        entry as List<*>
        val fields = (entry[1] as List<*>).map { it as ByteArray }.chunked(2).map { text(it[0]) to it[1] }
        RedisItem(text(entry[0]), fields.joinToString(", ") { "${it.first}=${text(it.second)}" }.toByteArray(), fields = fields)
      }
      RedisPage(entries, entries.lastOrNull()?.id.takeIf { entries.size == count })
    }
    else -> RedisPage(emptyList(), null)
  }

  /** Changes the string value and keeps the TTL. */
  fun setString(value: ByteArray) = run("SET", key, value, "KEEPTTL")

  fun hashSet(field: String, value: ByteArray) = run("HSET", key, field, value)

  fun hashDelete(field: String) = run("HDEL", key, field)

  /** Renames a field only when the new name is free, in one script. */
  fun hashRenameField(field: String, newField: String) {
    val done = run("EVAL", HASH_RENAME, "1", key, field, newField, keyIndex = 3) as Long
    require(done == 1L) { DataBundle.message("redis.key.field.exists", newField) }
  }

  fun listSet(index: Long, value: ByteArray) = run("LSET", key, index.toString(), value)

  /** Redis has no delete by index: one script sets the item to a unique mark and removes the mark. */
  fun listDelete(index: Long) = run("EVAL", LIST_DELETE, "1", key, index.toString(), "__restudio_delete_" + UUID.randomUUID(), keyIndex = 3)

  fun listPush(value: ByteArray, head: Boolean) = run(if (head) "LPUSH" else "RPUSH", key, value)

  fun setAdd(member: ByteArray) = run("SADD", key, member)

  fun setRemove(member: ByteArray) = run("SREM", key, member)

  /** Replaces a set member in one script, so the set never misses the member. */
  fun setReplace(old: ByteArray, new: ByteArray) = run("EVAL", SET_REPLACE, "1", key, old, new, keyIndex = 3)

  fun zsetAdd(member: ByteArray, score: String) {
    require(score.toDoubleOrNull() != null) { DataBundle.message("redis.key.error.score", score) }
    run("ZADD", key, score, member)
  }

  fun zsetRemove(member: ByteArray) = run("ZREM", key, member)

  fun zsetReplace(old: ByteArray, new: ByteArray, score: String) {
    require(score.toDoubleOrNull() != null) { DataBundle.message("redis.key.error.score", score) }
    run("EVAL", ZSET_REPLACE, "1", key, old, new, score, keyIndex = 3)
  }

  fun streamAdd(fields: List<Pair<String, ByteArray>>): String {
    require(fields.isNotEmpty()) { DataBundle.message("redis.key.error.items") }
    return text(run(listOf("XADD", key, "*") + fields.flatMap { listOf(it.first, it.second) }))
  }

  fun streamDelete(id: String) = run("XDEL", key, id)

  /** Renames the key only when the new name is free. */
  fun rename(newName: String) {
    require(run("RENAMENX", key, newName) == 1L) { DataBundle.message("redis.key.exists.rename", newName) }
  }

  /** Gives the key a TTL in seconds, or removes its expiry when [seconds] is null. */
  fun ttl(seconds: Long?) = if (seconds == null) run("PERSIST", key) else run("EXPIRE", key, seconds.toString())

  fun delete() = run("UNLINK", key)

  private fun run(vararg args: Any, keyIndex: Int = 1): Any? = run(args.toList(), keyIndex)

  private fun run(args: List<Any>, keyIndex: Int = 1): Any? = session.command(args, keyIndex)

  companion object {
    const val PAGE = 200

    /** The types whose value shows in the value viewer, without a table. */
    val VALUE_TYPES: Set<String> = setOf("string", RedisSession.JSON_TYPE)

    /** The arguments of `JSON.SET` that replace the whole document of [key]. */
    fun jsonSet(key: String, value: ByteArray): List<Any> = listOf("JSON.SET", key, "$", value)

    fun text(value: Any?): String = when (value) {
      is ByteArray -> String(value, Charsets.UTF_8)
      else -> value.toString()
    }

    private const val HASH_RENAME =
      "if redis.call('HEXISTS', KEYS[1], ARGV[2]) == 1 then return 0 end " +
      "local v = redis.call('HGET', KEYS[1], ARGV[1]) if not v then return 0 end " +
      "redis.call('HSET', KEYS[1], ARGV[2], v) redis.call('HDEL', KEYS[1], ARGV[1]) return 1"
    private const val LIST_DELETE = "redis.call('LSET', KEYS[1], ARGV[1], ARGV[2]); return redis.call('LREM', KEYS[1], 1, ARGV[2])"
    private const val SET_REPLACE = "redis.call('SREM', KEYS[1], ARGV[1]); return redis.call('SADD', KEYS[1], ARGV[2])"
    private const val ZSET_REPLACE = "redis.call('ZREM', KEYS[1], ARGV[1]); return redis.call('ZADD', KEYS[1], ARGV[3], ARGV[2])"
  }
}
