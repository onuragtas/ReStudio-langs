package dev.restudio.data.redis

import dev.restudio.data.DataBundle
import dev.restudio.data.api.CompletionModel
import dev.restudio.data.api.DataAdapter
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.EditTarget
import dev.restudio.data.api.RowEdit
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.TlsMode
import dev.restudio.data.model.TlsSupport
import org.apache.commons.pool2.impl.GenericObjectPoolConfig
import redis.clients.jedis.CommandArguments
import redis.clients.jedis.Connection
import redis.clients.jedis.DefaultJedisClientConfig
import redis.clients.jedis.HostAndPort
import redis.clients.jedis.Jedis
import redis.clients.jedis.JedisClientConfig
import redis.clients.jedis.RedisClient
import redis.clients.jedis.RedisProtocol
import redis.clients.jedis.RedisClusterClient
import redis.clients.jedis.RedisSentinelClient
import redis.clients.jedis.UnifiedJedis
import redis.clients.jedis.exceptions.JedisConnectionException
import redis.clients.jedis.exceptions.JedisDataException
import redis.clients.jedis.resps.ScanResult
import redis.clients.jedis.SslOptions
import redis.clients.jedis.SslVerifyMode
import redis.clients.jedis.commands.ProtocolCommand
import redis.clients.jedis.params.ScanParams
import redis.clients.jedis.params.SetParams
import redis.clients.jedis.params.ZAddParams
import redis.clients.jedis.util.SafeEncoder

/**
 * Connects to a single Redis server, a Redis Cluster or the master of a Sentinel group. The adapter asks the first
 * node that answers for its `redis_mode`, so the user does not select the mode.
 *
 * The host field takes one node or a comma-separated list. A URL can be `redis://user:password@host:port/db`,
 * `rediss://` for TLS, or `redis-sentinel://host1:26379,host2:26379/db#master`.
 */
class RedisAdapter : DataAdapter {
  override fun connect(config: ConnectionConfig, password: String?): DataSession {
    val target = RedisTarget.of(config, password)
    val clientConfig = clientConfig(config, target, target.user, target.password, target.database)
    var probeError: Exception? = null
    for (node in target.nodes) {
      val probe = try {
        probe(node, config, target)
      }
      catch (e: JedisConnectionException) {
        probeError = e
        continue
      }
      val (mode, sentinelConfig) = probe
      return when (mode) {
        "cluster" -> {
          require(target.database == 0) { DataBundle.message("redis.error.cluster.database") }
          // The client fails on a node that does not answer, so it gets the nodes from the first one that answered.
          val nodes = target.nodes.drop(target.nodes.indexOf(node)).toSet()
          val client = RedisClusterClient.builder().nodes(nodes).clientConfig(clientConfig).build()
          RedisSession(client, cluster = client)
        }
        "sentinel" -> {
          val master = target.master ?: onlyMaster(node, sentinelConfig)
          val client = RedisSentinelClient.builder()
            .masterName(master)
            .sentinels(target.nodes.toSet())
            .sentinelClientConfig(sentinelConfig)
            .clientConfig(clientConfig)
            .build()
          RedisSession(client)
        }
        else -> {
          // A pool of one connection, so a `SELECT` in the console stays in effect.
          fun client(database: Int): UnifiedJedis {
            val pool = GenericObjectPoolConfig<Connection>().apply { maxTotal = 1; maxIdle = 1 }
            val dbConfig = if (database == target.database) clientConfig else clientConfig(config, target, target.user, target.password, database)
            return RedisClient.builder().hostAndPort(node).clientConfig(dbConfig).poolConfig(pool).build()
          }
          RedisSession(client(target.database), database = target.database, openDatabase = ::client)
        }
      }.also { it.ping() }
    }
    throw probeError ?: IllegalStateException(DataBundle.message("redis.error.nodes", target.nodes.joinToString()))
  }

  /**
   * Reads the `redis_mode` of [node] and the client config for the Sentinel nodes. A Sentinel node often has no
   * password while the master has one; then the node rejects the `AUTH`, and the probe tries again without it.
   */
  private fun probe(node: HostAndPort, config: ConnectionConfig, target: RedisTarget): Pair<String, JedisClientConfig> {
    fun mode(clientConfig: JedisClientConfig) = Jedis(node, clientConfig).use { jedis ->
      jedis.info("server").lineSequence().firstOrNull { it.startsWith("redis_mode:") }?.substringAfter(':')?.trim() ?: "standalone"
    }
    val withAuth = clientConfig(config, target, target.user, target.password, 0)
    return try {
      mode(withAuth) to withAuth
    }
    catch (e: JedisDataException) {
      if (target.password == null || e.message?.contains("without any password configured") != true) throw e
      val noAuth = clientConfig(config, target, null, null, 0)
      mode(noAuth) to noAuth
    }
  }

  /** The master name when the Sentinel group watches one master. With more masters the URL must name one. */
  private fun onlyMaster(node: HostAndPort, sentinelConfig: JedisClientConfig): String {
    val masters = Jedis(node, sentinelConfig).use { jedis -> jedis.sentinelMasters().mapNotNull { it["name"] } }
    return masters.singleOrNull() ?: throw IllegalStateException(DataBundle.message("redis.error.master", masters.joinToString()))
  }

  private fun clientConfig(config: ConnectionConfig, target: RedisTarget, user: String?, password: String?, database: Int): JedisClientConfig =
    DefaultJedisClientConfig.builder()
      .user(user)
      .password(password)
      .database(database)
      // RESP3 gives a hash as a map. The result tables read the flat RESP2 replies.
      .protocol(RedisProtocol.RESP2)
      .connectionTimeoutMillis(10_000)
      .socketTimeoutMillis(60_000)
      .apply {
        if (target.tlsMode != TlsMode.DISABLE) sslOptions(sslOptions(target.tlsMode, config.tlsCaFile))
      }
      .build()

  /** Jedis reads the CA from a key store file, so a PEM CA file goes into a temporary PKCS12 store first. */
  private fun sslOptions(tlsMode: TlsMode, caFile: String): SslOptions {
    val builder = SslOptions.builder()
      .sslVerifyMode(if (tlsMode == TlsMode.VERIFY) SslVerifyMode.FULL else SslVerifyMode.INSECURE)
    if (tlsMode == TlsMode.VERIFY && caFile.isNotEmpty()) {
      val store = TlsSupport.pkcs12TrustStore(java.nio.file.Path.of(caFile))
      builder.truststore(store.toFile(), TlsSupport.TRUST_STORE_PASSWORD).trustStoreType("PKCS12")
    }
    return builder.build()
  }
}

/** The nodes and the credentials of a Redis connection, from the URL or from the fields. */
data class RedisTarget(
  val nodes: List<HostAndPort>,
  val user: String?,
  val password: String?,
  val database: Int,
  val tlsMode: TlsMode,
  val master: String?,
) {
  companion object {
    fun of(config: ConnectionConfig, password: String?): RedisTarget {
      if (!config.usesUrl) {
        return RedisTarget(
          config.endpoints().map { (host, port) -> HostAndPort(host, port) },
          config.user.ifEmpty { null }, password?.ifEmpty { null }, config.database.toIntOrNull() ?: 0, config.tlsMode, null,
        )
      }
      return parse(config.url.trim(), config.user.ifEmpty { null }, password?.ifEmpty { null }, config.tlsMode)
    }

    /**
     * Parses `scheme://[user[:password]@]host[:port][,host[:port]]/[db][#master]`. `java.net.URI` does not take a
     * node list, so the parser splits the parts itself. A `rediss` URL with TLS "off" in the dialog checks the
     * certificate.
     */
    fun parse(url: String, user: String?, password: String?, tlsMode: TlsMode): RedisTarget {
      val scheme = url.substringBefore("://")
      require(scheme in setOf("redis", "rediss", "redis-sentinel")) { DataBundle.message("url.error.scheme", "redis") }
      var rest = url.substringAfter("://")
      val master = rest.substringAfter('#', "").ifEmpty { null }?.let(::decode)
      rest = rest.substringBefore('#').substringBefore('?')
      val authority = rest.substringBefore('/')
      val path = rest.substringAfter('/', "")
      val credentials = authority.substringBeforeLast('@', "")
      val hosts = authority.substringAfterLast('@')
      val defaultPort = if (scheme == "redis-sentinel") 26379 else 6379
      val urlUser = credentials.substringBefore(':').ifEmpty { null }?.let(::decode)
      val urlPassword = credentials.substringAfter(':', "").ifEmpty { null }?.let(::decode)
      val nodes = ConnectionConfig.parseEndpoints(hosts, defaultPort).map { (host, port) -> HostAndPort(host, port) }
      require(nodes.isNotEmpty()) { DataBundle.message("url.error.host") }
      val database = path.ifEmpty { "0" }.toIntOrNull() ?: throw IllegalArgumentException(DataBundle.message("redis.error.database", path))
      val tls = if (scheme == "rediss" && tlsMode == TlsMode.DISABLE) TlsMode.VERIFY else tlsMode
      return RedisTarget(nodes, urlUser ?: user, urlPassword ?: password, database, tls, master)
    }

    private fun decode(text: String) = java.net.URLDecoder.decode(text, Charsets.UTF_8)
  }
}

/**
 * The tree groups the keys at the `:` separator, like `user:42:name` → `user` → `42` → `name`.
 *
 * The tree reads the keys with `SCAN`, never with `KEYS`, so a large database does not block the server.
 *
 * A single server has the numbered databases `db0`, `db1` and so on. When a database other than [database] has keys,
 * the top level of the tree shows one node for each database with keys. The keys of another database go through a
 * session of their own ([database]), so the console keeps its own `SELECT`.
 */
class RedisSession(
  private val jedis: UnifiedJedis,
  private val cluster: RedisClusterClient? = null,
  /** The database of the connection. The console starts in it. */
  val database: Int = 0,
  /** Opens a client for another database. It is null for a cluster and for Sentinel, where the tree shows one database. */
  private val openDatabase: ((Int) -> UnifiedJedis)? = null,
) : DataSession {
  override val consoleExtension: String = "redis"

  /** The sessions of the other databases, by number. */
  private val others = java.util.concurrent.ConcurrentHashMap<Int, RedisSession>()

  /**
   * The session of the database [db]. It is this session for [database], and also for a cluster or Sentinel, which have
   * one database only.
   */
  fun database(db: Int): RedisSession {
    val open = openDatabase ?: return this
    if (db == database) return this
    return others.computeIfAbsent(db) { RedisSession(open(it), database = it) }
  }

  override fun isAlive(): Boolean = runCatching { jedis.ping(); true }.getOrDefault(false)

  fun ping() {
    try {
      jedis.ping()
    }
    catch (e: Exception) {
      jedis.close()
      throw e
    }
  }

  override fun children(parent: DataNode?): List<DataNode> = children(parent, "")

  /**
   * With a [pattern], the server gives only the keys that match it (`SCAN MATCH`). A glob cannot also say "starts with
   * the prefix of the group", so the session drops the keys outside the group itself.
   */
  override fun children(parent: DataNode?, pattern: String): List<DataNode> {
    val db = parent?.path?.get(DB)?.toIntOrNull()
    if (parent != null && db != null) {
      // The keys of another database get its number in their path, so the editor and the actions find the database.
      val session = database(db)
      val nodes = session.keyChildren(parent.takeIf { it.kind == NodeKind.FOLDER }, pattern)
      return if (db == database) nodes else nodes.map { it.copy(path = it.path + (DB to db.toString())) }
    }
    if (parent == null && openDatabase != null) {
      val keyspace = RedisServerData.keyspace(command(listOf("INFO", "keyspace"), keyIndex = 0).let(RedisKeyData::text))
      if (keyspace.keys.any { it != database }) return databaseNodes(keyspace)
    }
    return keyChildren(parent, pattern)
  }

  /** One node for each database with keys, and for the database of the connection. */
  private fun databaseNodes(keyspace: Map<Int, Long>): List<DataNode> = (keyspace.keys + database).sorted().map { db ->
    val keys = DataBundle.message("redis.keys", keyspace[db] ?: 0L)
    val path = mapOf(DB to db.toString()) + if (db == database) mapOf(DEFAULT to "true") else emptyMap()
    DataNode(NodeKind.DATABASE, "db$db", path, if (db == database) DataBundle.message("redis.db.default", keys) else keys)
  }

  /** The key groups and the keys below [parent] in this database. */
  private fun keyChildren(parent: DataNode?, pattern: String): List<DataNode> {
    if (parent != null && parent.kind != NodeKind.FOLDER) return emptyList()
    val prefix = parent?.path?.get(PREFIX).orEmpty()
    val keys = if (pattern.isEmpty()) scan(escapeGlob(prefix) + "*") else scan(pattern).filter { it.startsWith(prefix) }
    val folders = sortedMapOf<String, Int>()
    val leaves = mutableListOf<String>()
    for (key in keys) {
      val rest = key.substring(prefix.length)
      val separator = rest.indexOf(SEPARATOR)
      if (separator < 0) leaves += key
      else folders.merge(rest.substring(0, separator), 1, Int::plus)
    }
    val info = typesAndTtls(leaves)
    return buildList {
      for ((name, count) in folders) {
        val detail = if (count >= SCAN_LIMIT) null else DataBundle.message("redis.keys", count)
        add(DataNode(NodeKind.FOLDER, name, mapOf(PREFIX to "$prefix$name$SEPARATOR"), detail))
      }
      for (key in leaves.sorted()) {
        val (type, ttl) = info.getValue(key)
        val detail = if (ttl >= 0) DataBundle.message("redis.ttl", type, ttl) else type
        add(DataNode(NodeKind.KEY, key.substring(prefix.length), mapOf(KEY to key, TYPE to type), detail, leaf = true))
      }
      if (keys.size >= SCAN_LIMIT) add(DataNode(NodeKind.OTHER, DataBundle.message("redis.more.keys", SCAN_LIMIT), leaf = true))
    }
  }

  /**
   * The first [limit] keys of the database, with `SCAN`. The search index of the connection uses it. The order of the
   * keys is the order of the server, so a larger database gives only a part of its keys.
   */
  fun scanKeys(limit: Int): List<String> = scan("*", limit).take(limit)

  /** The first [limit] keys that match the glob [pattern], with `SCAN`. A transfer of keys uses it. */
  fun scanKeys(pattern: String, limit: Int): List<String> = scan(pattern, limit).take(limit)

  /** In a cluster, each node has its own keys, so the scan asks each node. A replica repeats the keys of its master. */
  private fun scan(pattern: String, limit: Int = SCAN_LIMIT): List<String> {
    val keys = LinkedHashSet<String>()
    val params = ScanParams().match(pattern).count(1000)
    fun scanAll(scan: (String) -> ScanResult<String>) {
      var cursor = ScanParams.SCAN_POINTER_START
      do {
        val page = scan(cursor)
        keys += page.result
        cursor = page.cursor
      }
      while (cursor != ScanParams.SCAN_POINTER_START && keys.size < limit)
    }
    if (cluster == null) {
      scanAll { jedis.scan(it, params) }
    }
    else {
      for (pool in cluster.clusterNodes.values) {
        if (keys.size >= limit) break
        Jedis(pool.resource).use { node -> scanAll { node.scan(it, params) } }
      }
    }
    return keys.toList()
  }

  /** The type and the TTL in seconds (-1: no expiry) of each key, in one round trip. */
  private fun typesAndTtls(keys: List<String>): Map<String, Pair<String, Long>> {
    if (keys.isEmpty()) return emptyMap()
    // The pipeline holds a connection of the pool until it closes.
    val responses = jedis.pipelined().use { pipeline -> keys.map { pipeline.type(it) to pipeline.ttl(it) } }
    return keys.zip(responses) { key, (type, ttl) -> key to (type.get() to ttl.get()) }.toMap()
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
      JSON_TYPE -> "JSON.GET $quoted"
      else -> "TYPE $quoted"
    }
  }

  override fun execute(text: String): QueryResult {
    val start = System.nanoTime()
    val args = RedisCommandLine.parse(text)
    require(args.isNotEmpty()) { DataBundle.message("redis.error.empty") }
    val command = args[0].uppercase()
    val rest = args.drop(1).toTypedArray()
    // A cluster sends a command to the node of its first key. A command without a key goes to any node.
    val arguments = CommandArguments(RawCommand(command))
    rest.forEachIndexed { i, arg -> if (i == 0 && cluster != null) arguments.key(arg) else arguments.add(arg) }
    val reply = jedis.executeCommand(arguments)
    val result = RedisReplies.toResult(command, args, reply, (System.nanoTime() - start) / 1_000_000)
    return if (result is QueryResult.Table) result.copy(editTarget = editTarget(command, args)) else result
  }

  /**
   * The value of one key can change when the console shows all of it, or a list range from a known start.
   * The key columns of each type: string none, hash `field`, list `#`, set `value`, zset `member`.
   */
  private fun editTarget(command: String, args: List<String>): EditTarget? {
    val key = args.getOrNull(1) ?: return null
    fun target(type: String, keys: List<String>, editable: Set<String>, extra: Map<String, String> = emptyMap()) =
      EditTarget(keys, editable, mapOf(KEY to key, TYPE to type) + extra)
    return when {
      command == "GET" && args.size == 2 -> target("string", emptyList(), setOf("value"))
      command == "HGETALL" && args.size == 2 -> target("hash", listOf("field"), setOf("value"))
      command == "LRANGE" && args.size == 4 -> args[2].toLongOrNull()?.takeIf { it >= 0 }?.let {
        target("list", listOf("#"), setOf("value"), mapOf(START to it.toString()))
      }
      command == "SMEMBERS" && args.size == 2 -> target("set", listOf("value"), emptySet())
      command == "ZRANGE" && args.size == 5 && args[4].equals("WITHSCORES", ignoreCase = true) ->
        target("zset", listOf("member"), setOf("score"))
      else -> null
    }
  }

  /**
   * Writes the edits of one key. A string keeps its TTL (`KEEPTTL`). A list delete sets the item to a unique mark and
   * removes the mark, in one script, because Redis has no delete by index.
   */
  override fun applyEdits(target: EditTarget, edits: List<RowEdit>): Int {
    val key = target.handle.getValue(KEY)
    for (edit in edits) {
      val changes = (edit as? RowEdit.Update)?.changes.orEmpty()
      require(changes.values.none { it == null }) { DataBundle.message("redis.error.null") }
      when (target.handle.getValue(TYPE)) {
        "string" -> if (edit is RowEdit.Update) jedis.set(key, changes.getValue("value")!!, SetParams().keepTtl()) else jedis.del(key)
        "hash" -> {
          val field = edit.key.getValue("field")!!
          if (edit is RowEdit.Update) jedis.hset(key, field, changes.getValue("value")!!) else jedis.hdel(key, field)
        }
        "list" -> {
          val index = target.handle.getValue(START).toLong() + edit.key.getValue("#")!!.toLong() - 1
          if (edit is RowEdit.Update) jedis.lset(key, index, changes.getValue("value")!!)
          else {
            // A script runs as one step, also in a cluster, where MULTI is not available.
            val mark = "__restudio_delete_" + java.util.UUID.randomUUID()
            jedis.eval(DELETE_ITEM_SCRIPT, listOf(key), listOf(index.toString(), mark))
          }
        }
        "set" -> jedis.srem(key, edit.key.getValue("value")!!)
        "zset" -> {
          val member = edit.key.getValue("member")!!
          if (edit is RowEdit.Update) jedis.zadd(key, changes.getValue("score")!!.toDouble(), member, ZAddParams().xx())
          else jedis.zrem(key, member)
        }
        else -> error("The type ${target.handle[TYPE]} cannot change")
      }
    }
    return edits.size
  }

  override fun completionModel(): CompletionModel = CompletionModel(keywords = COMMANDS)

  override fun command(args: List<Any>, keyIndex: Int): Any? {
    require(args.isNotEmpty()) { DataBundle.message("redis.error.empty") }
    val arguments = CommandArguments(RawCommand(args[0].toString().uppercase()))
    args.drop(1).forEachIndexed { i, arg ->
      val bytes = arg as? ByteArray ?: SafeEncoder.encode(arg.toString())
      if (i + 1 == keyIndex && cluster != null) arguments.key(bytes) else arguments.add(bytes)
    }
    return jedis.executeCommand(arguments)
  }

  /**
   * The type and the memory in bytes of each of [keys], in one round trip. The memory is null when the server does not
   * give it, for example for a key that expired.
   */
  fun typesAndMemory(keys: List<String>): List<Pair<String, Long?>> {
    if (keys.isEmpty()) return emptyList()
    val responses = jedis.pipelined().use { pipeline -> keys.map { pipeline.type(it) to pipeline.memoryUsage(it) } }
    return responses.map { (type, memory) -> type.get() to runCatching { memory.get() }.getOrNull() }
  }

  /**
   * Listens to the channels that match [patterns] (`PSUBSCRIBE`). The call blocks until [listener] unsubscribes, so
   * use a session of its own and a background thread.
   */
  fun psubscribe(listener: redis.clients.jedis.JedisPubSub, patterns: List<String>) {
    jedis.psubscribe(listener, *patterns.toTypedArray())
  }

  override fun close() {
    others.values.forEach { runCatching { it.close() } }
    others.clear()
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
      EXPIRE PEXPIRE PERSIST RENAME KEYS SCAN DBSIZE FLUSHDB SELECT PING INFO CONFIG CLIENT MEMORY OBJECT DUMP SLOWLOG
      HGET HSET HMGET HGETALL HDEL HEXISTS HKEYS HVALS HLEN HINCRBY HSCAN
      LPUSH RPUSH LPOP RPOP LRANGE LLEN LINDEX LSET LREM LTRIM
      SADD SREM SMEMBERS SISMEMBER SCARD SPOP SRANDMEMBER SINTER SUNION SDIFF SSCAN
      ZADD ZREM ZRANGE ZREVRANGE ZRANGEBYSCORE ZSCORE ZCARD ZCOUNT ZINCRBY ZRANK ZSCAN
      XADD XRANGE XREVRANGE XLEN XREAD XINFO XDEL XTRIM
      PUBLISH PUBSUB SUBSCRIBE EVAL EVALSHA SCRIPT MULTI EXEC DISCARD WATCH
      JSON.GET JSON.SET JSON.DEL JSON.TYPE JSON.MGET JSON.ARRAPPEND JSON.NUMINCRBY JSON.OBJKEYS
    """.trim().split(Regex("\\s+"))
    private const val DELETE_ITEM_SCRIPT = "redis.call('LSET', KEYS[1], ARGV[1], ARGV[2]); return redis.call('LREM', KEYS[1], 1, ARGV[2])"
    private const val SEPARATOR = ':'
    /** A key of [DataNode.path]. */
    const val PREFIX = "prefix"
    /** A key of [DataNode.path]. */
    const val KEY = "key"
    /** A key of [DataNode.path]. */
    const val TYPE = "type"
    /** A key of [DataNode.path]: the number of the database of a database node and of the keys in another database. */
    const val DB = "db"
    /** A key of [DataNode.path]: "true" on the node of the database of the connection. */
    const val DEFAULT = "default"
    /** The type name of a RedisJSON key. */
    const val JSON_TYPE = "ReJSON-RL"
    private const val START = "start"

    fun escapeGlob(text: String) = text.replace(Regex("""[\\*?\[\]]""")) { "\\" + it.value }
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
    // A string value is a one-cell table, so it can change like the other types.
    if (command == "GET" && value is String) return QueryResult.Table(listOf("value"), listOf(listOf(value)), false, millis)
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

/** The Redis session of this session, also through an SSH tunnel, or null for another kind of data source. */
fun DataSession.redis(): RedisSession? = when (this) {
  is RedisSession -> this
  is dev.restudio.data.ssh.TunneledSession -> delegate.redis()
  else -> null
}

/** The session of the Redis database [db], or this session when [db] is null or the session is not Redis. */
fun DataSession.inDatabase(db: Int?): DataSession = if (db == null) this else redis()?.database(db) ?: this
