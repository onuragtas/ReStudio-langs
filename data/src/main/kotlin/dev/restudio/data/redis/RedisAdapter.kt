package dev.restudio.data.redis

import dev.restudio.data.DataBundle
import dev.restudio.data.api.CompletionModel
import dev.restudio.data.api.DataAdapter
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.model.ConnectionConfig
import redis.clients.jedis.DefaultJedisClientConfig
import redis.clients.jedis.HostAndPort
import redis.clients.jedis.Jedis
import redis.clients.jedis.commands.ProtocolCommand
import redis.clients.jedis.params.ScanParams
import redis.clients.jedis.util.SafeEncoder

class RedisAdapter : DataAdapter {
  override fun connect(config: ConnectionConfig, password: String?): DataSession {
    val clientConfig = DefaultJedisClientConfig.builder()
      .user(config.user.ifEmpty { null })
      .password(password?.ifEmpty { null })
      .database(config.database.toIntOrNull() ?: 0)
      .connectionTimeoutMillis(10_000)
      .socketTimeoutMillis(60_000)
      .build()
    val jedis = Jedis(HostAndPort(config.host, config.port), clientConfig)
    try {
      jedis.ping()
    }
    catch (e: Exception) {
      jedis.close()
      throw e
    }
    return RedisSession(jedis)
  }
}

/**
 * The tree groups the keys at the `:` separator, like `user:42:name` → `user` → `42` → `name`.
 *
 * The tree reads the keys with `SCAN`, never with `KEYS`, so a large database does not block the server.
 */
class RedisSession(private val jedis: Jedis) : DataSession {
  override val consoleExtension: String = "redis"

  override fun children(parent: DataNode?): List<DataNode> {
    if (parent != null && parent.kind != NodeKind.FOLDER) return emptyList()
    val prefix = parent?.path?.get(PREFIX).orEmpty()
    val keys = scan(escapeGlob(prefix) + "*")
    val folders = sortedMapOf<String, Int>()
    val leaves = mutableListOf<String>()
    for (key in keys) {
      val rest = key.substring(prefix.length)
      val separator = rest.indexOf(SEPARATOR)
      if (separator < 0) leaves += key
      else folders.merge(rest.substring(0, separator), 1, Int::plus)
    }
    val types = typesOf(leaves)
    return buildList {
      for ((name, count) in folders) {
        val detail = if (count >= SCAN_LIMIT) null else DataBundle.message("redis.keys", count)
        add(DataNode(NodeKind.FOLDER, name, mapOf(PREFIX to "$prefix$name$SEPARATOR"), detail))
      }
      for (key in leaves.sorted()) {
        add(DataNode(NodeKind.KEY, key.substring(prefix.length), mapOf(KEY to key, TYPE to types.getValue(key)), types[key], leaf = true))
      }
      if (keys.size >= SCAN_LIMIT) add(DataNode(NodeKind.OTHER, DataBundle.message("redis.more.keys", SCAN_LIMIT), leaf = true))
    }
  }

  private fun scan(pattern: String): List<String> {
    val keys = LinkedHashSet<String>()
    val params = ScanParams().match(pattern).count(1000)
    var cursor = ScanParams.SCAN_POINTER_START
    do {
      val page = jedis.scan(cursor, params)
      keys += page.result
      cursor = page.cursor
    }
    while (cursor != ScanParams.SCAN_POINTER_START && keys.size < SCAN_LIMIT)
    return keys.toList()
  }

  private fun typesOf(keys: List<String>): Map<String, String> {
    if (keys.isEmpty()) return emptyMap()
    val pipeline = jedis.pipelined()
    val responses = keys.map { pipeline.type(it) }
    pipeline.sync()
    return keys.zip(responses) { key, response -> key to response.get() }.toMap()
  }

  override fun previewQuery(node: DataNode): String? {
    val key = node.path[KEY] ?: return null
    val quoted = RedisCommandLine.quote(key)
    return when (node.path[TYPE]) {
      "string" -> "GET $quoted"
      "hash" -> "HGETALL $quoted"
      "list" -> "LRANGE $quoted 0 99"
      "set" -> "SMEMBERS $quoted"
      "zset" -> "ZRANGE $quoted 0 99 WITHSCORES"
      "stream" -> "XRANGE $quoted - + COUNT 100"
      else -> "TYPE $quoted"
    }
  }

  override fun execute(text: String): QueryResult {
    val start = System.nanoTime()
    val args = RedisCommandLine.parse(text)
    require(args.isNotEmpty()) { DataBundle.message("redis.error.empty") }
    val command = args[0].uppercase()
    val reply = jedis.sendCommand(RawCommand(command), *args.drop(1).toTypedArray())
    return RedisReplies.toResult(command, args, reply, (System.nanoTime() - start) / 1_000_000)
  }

  override fun completionModel(): CompletionModel = CompletionModel(keywords = COMMANDS)

  override fun close() {
    jedis.close()
  }

  private class RawCommand(name: String) : ProtocolCommand {
    private val raw = SafeEncoder.encode(name)
    override fun getRaw(): ByteArray = raw
  }

  companion object {
    const val SCAN_LIMIT = 5000

    /** The commands that the console completion offers. */
    val COMMANDS: List<String> = """
      GET SET MGET MSET SETEX SETNX GETSET GETDEL INCR INCRBY DECR DECRBY APPEND STRLEN DEL UNLINK EXISTS TYPE TTL PTTL
      EXPIRE PEXPIRE PERSIST RENAME KEYS SCAN DBSIZE FLUSHDB SELECT PING INFO CONFIG CLIENT MEMORY OBJECT DUMP
      HGET HSET HMGET HGETALL HDEL HEXISTS HKEYS HVALS HLEN HINCRBY HSCAN
      LPUSH RPUSH LPOP RPOP LRANGE LLEN LINDEX LSET LREM LTRIM
      SADD SREM SMEMBERS SISMEMBER SCARD SPOP SRANDMEMBER SINTER SUNION SDIFF SSCAN
      ZADD ZREM ZRANGE ZREVRANGE ZRANGEBYSCORE ZSCORE ZCARD ZCOUNT ZINCRBY ZRANK ZSCAN
      XADD XRANGE XREVRANGE XLEN XREAD XINFO XDEL XTRIM
      PUBLISH PUBSUB SUBSCRIBE EVAL EVALSHA SCRIPT MULTI EXEC DISCARD WATCH
    """.trim().split(Regex("\\s+"))
    private const val SEPARATOR = ':'
    private const val PREFIX = "prefix"
    private const val KEY = "key"
    private const val TYPE = "type"

    private fun escapeGlob(text: String) = text.replace(Regex("""[\\*?\[\]]""")) { "\\" + it.value }
  }
}

/** Splits a Redis command line into its arguments, like `redis-cli`: quotes group the words, `\` escapes a character. */
object RedisCommandLine {
  fun parse(text: String): List<String> {
    val args = mutableListOf<String>()
    val current = StringBuilder()
    var quote: Char? = null
    var inArg = false
    var i = 0
    while (i < text.length) {
      val c = text[i]
      when {
        quote != null && c == '\\' && i + 1 < text.length -> {
          current.append(unescape(text[i + 1])); i++
        }
        quote != null && c == quote -> quote = null
        quote != null -> current.append(c)
        c == '"' || c == '\'' -> {
          quote = c; inArg = true
        }
        c.isWhitespace() -> if (inArg) {
          args += current.toString(); current.clear(); inArg = false
        }
        else -> {
          current.append(c); inArg = true
        }
      }
      i++
    }
    if (inArg) args += current.toString()
    return args
  }

  fun quote(arg: String): String =
    if (arg.isNotEmpty() && arg.none { it.isWhitespace() || it == '"' || it == '\'' || it == '\\' }) arg
    else "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

  private fun unescape(c: Char) = when (c) {
    'n' -> '\n'
    't' -> '\t'
    'r' -> '\r'
    else -> c
  }
}

/** Converts a raw Redis reply into a result table or a message. */
object RedisReplies {
  private val PAIR_COMMANDS = setOf("HGETALL", "CONFIG")

  fun toResult(command: String, args: List<String>, reply: Any?, millis: Long): QueryResult {
    val value = decode(reply)
    if (value !is List<*>) return QueryResult.Message(value?.toString() ?: "(nil)", millis)
    val withScores = args.any { it.equals("WITHSCORES", ignoreCase = true) }
    return when {
      (command in PAIR_COMMANDS || withScores) && value.size % 2 == 0 && value.all { it !is List<*> } -> {
        val columns = if (withScores) listOf("member", "score") else listOf("field", "value")
        QueryResult.Table(columns, value.chunked(2).map { pair -> pair.map { it?.toString() } }, false, millis)
      }
      command == "SCAN" || command == "HSCAN" || command == "SSCAN" || command == "ZSCAN" -> {
        val items = (value.getOrNull(1) as? List<*>).orEmpty()
        QueryResult.Table(listOf("#", "value"), items.mapIndexed { i, it -> listOf((i + 1).toString(), it?.toString()) }, false, millis)
      }
      else -> QueryResult.Table(listOf("#", "value"), value.mapIndexed { i, it -> listOf((i + 1).toString(), show(it)) }, false, millis)
    }
  }

  private fun decode(reply: Any?): Any? = when (reply) {
    is ByteArray -> SafeEncoder.encode(reply)
    is List<*> -> reply.map(::decode)
    else -> reply
  }

  private fun show(value: Any?): String? = when (value) {
    null -> null
    is List<*> -> value.joinToString(prefix = "[", postfix = "]") { show(it) ?: "(nil)" }
    else -> value.toString()
  }
}
