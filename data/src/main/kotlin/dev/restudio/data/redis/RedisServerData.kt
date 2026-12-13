package dev.restudio.data.redis

import dev.restudio.data.api.DataSession
import redis.clients.jedis.JedisPubSub
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** One line of `INFO`: the [section] (for example `memory`), the [name] and the [value]. */
data class RedisInfoEntry(val section: String, val name: String, val value: String)

/** One entry of `SLOWLOG GET`. [time] is in seconds since 1970; [micros] is the run time in microseconds. */
data class RedisSlowEntry(val id: Long, val time: Long, val micros: Long, val command: String, val client: String, val clientName: String)

/** The memory of one key. [memory] is in bytes. */
data class RedisKeyMemory(val key: String, val type: String, val memory: Long)

/** The keys with the same prefix. [memory] is the sum of their memory in bytes. */
data class RedisPrefixMemory(val prefix: String, val keys: Int, val memory: Long)

/**
 * The result of the memory analysis. [scanned] keys came from `SCAN`. When [complete] is false, the database has more
 * keys than the sample, so the numbers show a part of the database.
 */
data class RedisMemoryReport(val biggest: List<RedisKeyMemory>, val prefixes: List<RedisPrefixMemory>, val scanned: Int, val complete: Boolean)

/** One message of a Pub/Sub channel. [time] is in milliseconds since 1970. */
data class RedisMessage(val time: Long, val pattern: String, val channel: String, val message: String)

/**
 * Reads the server screens of a Redis connection: `INFO`, `SLOWLOG`, `CLIENT LIST` and the memory of the keys. The
 * commands go through [DataSession.command]. In a cluster, a command without a key goes to one node.
 */
object RedisServerData {
  /** The `INFO` names that the summary shows, in this order. */
  val SUMMARY: List<String> = listOf(
    "redis_version", "redis_mode", "role", "uptime_in_seconds", "connected_clients", "blocked_clients", "used_memory_human",
    "used_memory_peak_human", "maxmemory_human", "maxmemory_policy", "mem_fragmentation_ratio", "total_commands_processed",
    "instantaneous_ops_per_sec", "keyspace_hits", "keyspace_misses", "evicted_keys", "expired_keys",
  )

  fun info(session: DataSession): List<RedisInfoEntry> = parseInfo(RedisKeyData.text(session.command(listOf("INFO", "everything"), keyIndex = 0)))

  /** Splits the text of `INFO` into its sections and lines. A `# Name` line starts a section. */
  fun parseInfo(text: String): List<RedisInfoEntry> {
    var section = ""
    val entries = mutableListOf<RedisInfoEntry>()
    for (raw in text.lineSequence()) {
      val line = raw.trim()
      when {
        line.isEmpty() -> Unit
        line.startsWith("#") -> section = line.removePrefix("#").trim().lowercase()
        ':' in line -> entries += RedisInfoEntry(section, line.substringBefore(':'), line.substringAfter(':'))
      }
    }
    return entries
  }

  /** The number of keys of each database, from the `keyspace` section of `INFO`: `db0:keys=5,expires=1,avg_ttl=0`. */
  fun keyspace(info: String): Map<Int, Long> = parseInfo(info)
    .filter { it.name.startsWith("db") && it.name.drop(2).toIntOrNull() != null }
    .associate { entry ->
      val keys = entry.value.split(',').firstOrNull { it.startsWith("keys=") }?.substringAfter('=')?.toLongOrNull() ?: 0L
      entry.name.drop(2).toInt() to keys
    }
    .filterValues { it > 0 }

  /** The lines of [entries] that the summary shows, and the total key count of the databases. */
  fun summary(entries: List<RedisInfoEntry>): List<Pair<String, String>> {
    val byName = entries.associate { it.name to it.value }
    val keys = entries.filter { it.section == "keyspace" }.sumOf { e ->
      e.value.split(',').firstOrNull { it.startsWith("keys=") }?.substringAfter('=')?.toLongOrNull() ?: 0L
    }
    return SUMMARY.mapNotNull { name -> byName[name]?.let { name to it } } + ("keys" to keys.toString())
  }

  /** The last [count] entries of the slow log. */
  fun slowlog(session: DataSession, count: Int = 128): List<RedisSlowEntry> =
    parseSlowlog(session.command(listOf("SLOWLOG", "GET", count.toString()), keyIndex = 0) as List<*>)

  /**
   * Reads the reply of `SLOWLOG GET`. Each entry is `[id, time, micros, [args], client, name]`. Redis before 4.0 has no
   * client and no name.
   */
  fun parseSlowlog(reply: List<*>): List<RedisSlowEntry> = reply.map { item ->
    val entry = item as List<*>
    val args = (entry[3] as List<*>).joinToString(" ") { RedisCommandLine.quote(RedisKeyData.text(it)) }
    RedisSlowEntry(
      (entry[0] as Number).toLong(), (entry[1] as Number).toLong(), (entry[2] as Number).toLong(), args,
      entry.getOrNull(4)?.let(RedisKeyData::text).orEmpty(), entry.getOrNull(5)?.let(RedisKeyData::text).orEmpty(),
    )
  }

  /** The clients of the server, one map of `name=value` fields for each client. */
  fun clients(session: DataSession): List<Map<String, String>> = parseClients(RedisKeyData.text(session.command(listOf("CLIENT", "LIST"), keyIndex = 0)))

  /** Reads the text of `CLIENT LIST`: one line for each client, `id=5 addr=127.0.0.1:5000 name= age=3 …`. */
  fun parseClients(text: String): List<Map<String, String>> = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
    // The value of `cmd` and `name` has no space, so a split at the spaces is safe.
    line.split(' ').filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
  }.toList()

  /** The columns of the client table, in this order. Other fields stay out of the table. */
  val CLIENT_COLUMNS: List<String> = listOf("id", "addr", "name", "user", "age", "idle", "db", "cmd", "flags", "lib-name")

  /** Closes the connection of the client [id]. Gives true when the server found the client. */
  fun killClient(session: DataSession, id: String): Boolean = session.command(listOf("CLIENT", "KILL", "ID", id), keyIndex = 0) == 1L

  /**
   * Reads up to [sample] keys with `SCAN` and their memory with `MEMORY USAGE`, in pages of [PAGE] keys. Gives the [top]
   * biggest keys and the memory of each prefix. A prefix is the key up to its [depth]-th `:`. A key with fewer parts is
   * its own group under the empty prefix.
   */
  fun memory(session: RedisSession, sample: Int, top: Int = 100, depth: Int = 1): RedisMemoryReport {
    val keys = session.scanKeys(sample)
    val measured = keys.chunked(PAGE).flatMap { page ->
      page.zip(session.typesAndMemory(page)) { key, (type, memory) -> RedisKeyMemory(key, type, memory ?: 0L) }
    }.filter { it.type != "none" }
    return report(measured, keys.size >= sample, top, depth)
  }

  /** Sorts [keys] by memory and groups them by prefix. See [memory]. */
  fun report(keys: List<RedisKeyMemory>, truncated: Boolean, top: Int, depth: Int): RedisMemoryReport {
    val biggest = keys.sortedByDescending { it.memory }.take(top)
    val prefixes = keys.groupBy { prefix(it.key, depth) }
      .map { (prefix, group) -> RedisPrefixMemory(prefix, group.size, group.sumOf { it.memory }) }
      .sortedByDescending { it.memory }
    return RedisMemoryReport(biggest, prefixes, keys.size, !truncated)
  }

  /** The key up to and with its [depth]-th `:`, like `user:` for `user:42:name` at depth 1. A key with fewer parts gives "". */
  fun prefix(key: String, depth: Int): String {
    var end = -1
    repeat(depth) {
      end = key.indexOf(':', end + 1)
      if (end < 0) return ""
    }
    return key.substring(0, end + 1)
  }

  /** Sends [message] to [channel]. Gives the number of clients that got it. */
  fun publish(session: DataSession, channel: String, message: String): Long =
    session.command(listOf("PUBLISH", channel, message), keyIndex = 0) as Long

  private const val PAGE = 500
}

/**
 * Listens to the channels that match some patterns, on a session of its own. `PSUBSCRIBE` blocks its connection, so the
 * listener runs on its own thread. [stop] ends the subscription and closes the session.
 */
class RedisSubscriber(
  private val session: DataSession,
  private val onMessage: (RedisMessage) -> Unit,
  /** Gets null when the subscription ends after [stop], or the error that ended it. */
  private val onEnd: (Throwable?) -> Unit,
) {
  private val subscribed = CountDownLatch(1)
  @Volatile private var stopped = false
  private var worker: Thread? = null

  private val pubSub = object : JedisPubSub() {
    override fun onPMessage(pattern: String, channel: String, message: String) =
      onMessage(RedisMessage(System.currentTimeMillis(), pattern, channel, message))

    override fun onPSubscribe(pattern: String, subscribedChannels: Int) = subscribed.countDown()
  }

  /** Starts to listen to [patterns]. The call does not block. */
  fun start(patterns: List<String>) {
    require(patterns.isNotEmpty())
    val redis = requireNotNull(session.redis())
    worker = thread(name = "ReStudio Redis Pub/Sub", isDaemon = true) {
      val error = runCatching { redis.psubscribe(pubSub, patterns) }.exceptionOrNull()
      subscribed.countDown()
      onEnd(if (stopped) null else error)
    }
  }

  /** Waits until the server confirms the subscription. Gives false after [millis]. */
  fun awaitSubscribed(millis: Long): Boolean = subscribed.await(millis, TimeUnit.MILLISECONDS) && pubSub.isSubscribed

  /** Ends the subscription and closes the session. It waits at most two seconds for the thread. */
  fun stop() {
    stopped = true
    runCatching { if (pubSub.isSubscribed) pubSub.punsubscribe() }
    worker?.join(2_000)
    runCatching { session.close() }
  }
}
