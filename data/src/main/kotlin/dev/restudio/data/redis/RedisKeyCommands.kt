package dev.restudio.data.redis

import dev.restudio.data.DataBundle

/** The Redis types that the "New Key" dialog can make. */
enum class RedisKeyType(val id: String) {
  STRING("string"), HASH("hash"), LIST("list"), SET("set"), ZSET("zset"), STREAM("stream");

  /** The combo box of the dialog shows the Redis name. */
  override fun toString(): String = id
}

/**
 * Makes the command lines of the key actions in the tree. The session runs them with
 * [dev.restudio.data.api.DataSession.execute], so they also work through an SSH tunnel and in a cluster.
 *
 * Each command has one key, so a cluster sends it to the node of that key.
 */
object RedisKeyCommands {
  /**
   * The commands that make [key] of [type] from [value] and give it the [ttl] in seconds, if any.
   *
   * [value] has one item on each line. A string takes the whole text. A hash and a stream take `field=value` lines, a
   * sorted set takes `member=score` lines, and a list and a set take one value on each line. An empty line is skipped.
   */
  fun create(key: String, type: RedisKeyType, value: String, ttl: Long?): List<String> {
    require(key.isNotEmpty()) { DataBundle.message("redis.key.error.name") }
    require(ttl == null || ttl > 0) { DataBundle.message("redis.key.error.ttl") }
    val k = q(key)
    val lines = value.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (type != RedisKeyType.STRING) require(lines.isNotEmpty()) { DataBundle.message("redis.key.error.items") }
    val create = when (type) {
      RedisKeyType.STRING -> "SET $k ${q(value)}" + (ttl?.let { " EX $it" } ?: "")
      RedisKeyType.HASH -> "HSET $k " + pairs(lines).joinToString(" ") { (f, v) -> "${q(f)} ${q(v)}" }
      RedisKeyType.LIST -> "RPUSH $k " + lines.joinToString(" ", transform = ::q)
      RedisKeyType.SET -> "SADD $k " + lines.joinToString(" ", transform = ::q)
      RedisKeyType.ZSET -> "ZADD $k " + pairs(lines).joinToString(" ") { (member, score) ->
        require(score.toDoubleOrNull() != null) { DataBundle.message("redis.key.error.score", score) }
        "$score ${q(member)}"
      }
      RedisKeyType.STREAM -> "XADD $k * " + pairs(lines).joinToString(" ") { (f, v) -> "${q(f)} ${q(v)}" }
    }
    return listOfNotNull(create, ttl?.takeIf { type != RedisKeyType.STRING }?.let { "EXPIRE $k $it" })
  }

  /** The command that renames [key] only when [newName] does not exist. */
  fun rename(key: String, newName: String): String {
    require(newName.isNotEmpty()) { DataBundle.message("redis.key.error.name") }
    return "RENAMENX ${q(key)} ${q(newName)}"
  }

  /** The command that gives [key] the [ttl] in seconds, or removes its expiry when [ttl] is null. */
  fun ttl(key: String, ttl: Long?): String {
    require(ttl == null || ttl > 0) { DataBundle.message("redis.key.error.ttl") }
    return if (ttl == null) "PERSIST ${q(key)}" else "EXPIRE ${q(key)} $ttl"
  }

  /** The command that deletes [key]. `UNLINK` frees a large value in the background. */
  fun delete(key: String): String = "UNLINK ${q(key)}"

  /** Splits `name=value` lines at the first `=`. */
  private fun pairs(lines: List<String>): List<Pair<String, String>> = lines.map { line ->
    val equals = line.indexOf('=')
    require(equals > 0) { DataBundle.message("redis.key.error.pair", line) }
    line.substring(0, equals).trim() to line.substring(equals + 1).trim()
  }

  private fun q(text: String) = RedisCommandLine.quote(text)
}
