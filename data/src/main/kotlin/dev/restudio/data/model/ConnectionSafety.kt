package dev.restudio.data.model

/**
 * The environment of a connection. Each type gives the default color and the default write rules of the connection
 * dialog. The user can change these defaults for each connection.
 */
enum class ConnectionType(
  /** The default color as `#RRGGBB`. Empty means no color. */
  val defaultColor: String,
  val defaultConfirmWrites: Boolean,
  val defaultReadOnly: Boolean = false,
) {
  NONE("", false),
  DEV("#3E9B4F", false),
  TEST("#D9A400", false),
  STAGING("#E0752D", false),
  PROD("#D9443F", true);

  companion object {
    private val WORDS = listOf(
      PROD to setOf("prod", "prd", "production", "live", "canli"),
      STAGING to setOf("staging", "stage", "stg", "preprod", "uat"),
      TEST to setOf("test", "testing", "qa", "sit"),
      DEV to setOf("dev", "development", "local", "localhost", "sandbox"),
    )

    /**
     * Guesses the environment from the words of the name, the host, the URL and the database of [config], for example
     * "orders-prod" or "db.stg.example.com". A production word wins over the others. Gives null when no word matches.
     */
    fun guess(config: ConnectionConfig): ConnectionType? {
      val words = listOf(config.name, config.host, config.url, config.database).flatMap { it.lowercase().split(Regex("[^a-z0-9]+")) }.toSet()
      if ("127" in words && config.host.trim().startsWith("127.")) return DEV
      return WORDS.firstOrNull { (_, names) -> names.any { it in words } || words.any { word -> names.any { word.startsWith(it) && word.drop(it.length).all(Char::isDigit) && word.length > it.length } } }?.first
    }
  }
}

/** The color of [ConnectionConfig] as `#RRGGBB`: its own color, or else the color of its type. Empty means no color. */
val ConnectionConfig.effectiveColor: String
  get() = color.trim().ifEmpty { connectionType.defaultColor }

/** What the IDE does before a change of data or schema. */
enum class WriteDecision { ALLOW, CONFIRM, DENY }

/**
 * The write rules of a connection. The console, the data editor, the Redis key editor and the tree use them before a
 * change.
 */
object WriteGuard {
  /** The decision for a change on [config]. A [write] of false is a read, which the IDE always allows. */
  fun decide(config: ConnectionConfig?, write: Boolean): WriteDecision = when {
    config == null || !write -> WriteDecision.ALLOW
    config.readOnly -> WriteDecision.DENY
    config.confirmWrites -> WriteDecision.CONFIRM
    else -> WriteDecision.ALLOW
  }

  /** The decision for the console [text] of a console with the file [extension]. */
  fun decide(config: ConnectionConfig?, extension: String, text: String): WriteDecision =
    if (config == null || !config.readOnly && !config.confirmWrites) WriteDecision.ALLOW else decide(config, isWrite(extension, text))

  /**
   * True when the console [text] can change data or schema. The check reads the command names only. An unknown command
   * counts as a change, so a protected connection asks too often rather than too rarely.
   */
  fun isWrite(extension: String, text: String): Boolean {
    val clean = stripComments(text)
    if (clean.isBlank()) return false
    return when (extension) {
      "sql" -> splitSql(clean).any(::isSqlWrite)
      "redis" -> clean.lines().map { it.trim() }.filter { it.isNotEmpty() }.any { !isRedisRead(it) }
      "js" -> MONGO_WRITE.containsMatchIn(clean)
      "es" -> isElasticWrite(clean)
      "kafka" -> clean.lines().map { it.trim() }.filter { it.isNotEmpty() }.any { it.substringBefore(' ').lowercase() !in KAFKA_READS }
      "rabbitmq" -> clean.lines().map { it.trim() }.filter { it.isNotEmpty() }.any { it.substringBefore(' ').lowercase() !in dev.restudio.data.rabbitmq.RabbitSession.READS }
      "kubectl" -> clean.lines().map { it.trim() }.filter { it.isNotEmpty() }.any { !dev.restudio.data.k8s.KubernetesSession.isRead(it) }
      else -> true
    }
  }

  private fun stripComments(text: String): String =
    text.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), " ")
      .lines().joinToString("\n") { line -> if (line.trimStart().startsWith("--") || line.trimStart().startsWith("//") || line.trimStart().startsWith("#")) "" else line }

  /** Splits at `;` outside of quotes. */
  private fun splitSql(text: String): List<String> {
    val parts = mutableListOf<String>()
    val current = StringBuilder()
    var quote: Char? = null
    for (c in text) {
      if (quote != null) {
        if (c == quote) quote = null
      }
      else if (c == '\'' || c == '"' || c == '`') quote = c
      else if (c == ';') {
        parts += current.toString()
        current.clear()
        continue
      }
      current.append(c)
    }
    parts += current.toString()
    return parts.filter { it.isNotBlank() }
  }

  private fun isSqlWrite(statement: String): Boolean {
    // The words in quotes are names or values, not commands.
    val words = statement.replace(Regex("""'[^']*'|"[^"]*"|`[^`]*`"""), " ")
    val first = Regex("""[A-Za-z]+""").find(words)?.value?.uppercase() ?: return false
    if (first !in SQL_READS) return true
    return SQL_WRITE_WORD.containsMatchIn(words)
  }

  /** A Redis command reads when its name reads, or its name and its subcommand read, like `CLIENT LIST`. */
  private fun isRedisRead(line: String): Boolean {
    val words = line.split(Regex("\\s+")).map { it.uppercase() }
    return words[0] in REDIS_READS || words[0] in REDIS_READ_ALL || "${words[0]} ${words.getOrNull(1).orEmpty()}" in REDIS_READ_SUBCOMMANDS
  }

  private fun isElasticWrite(text: String): Boolean {
    val first = text.lines().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return false
    val method = first.substringBefore(' ').uppercase()
    val path = first.substringAfter(' ', "").substringBefore('?')
    return when (method) {
      "GET", "HEAD" -> false
      "POST" -> ELASTIC_READ_ENDPOINTS.none { path.endsWith(it) }
      else -> true
    }
  }

  private val SQL_READS = setOf("SELECT", "WITH", "SHOW", "EXPLAIN", "DESCRIBE", "DESC", "VALUES", "TABLE", "PRAGMA")
  private val SQL_WRITE_WORD =
    Regex("""(?i)\b(insert|update|delete|merge|upsert|replace|drop|alter|create|truncate|rename|grant|revoke|into)\b""")
  private val REDIS_READS = setOf(
    "GET", "MGET", "GETRANGE", "STRLEN", "EXISTS", "TYPE", "TTL", "PTTL", "KEYS", "SCAN", "DBSIZE", "PING", "INFO", "ECHO",
    "HGET", "HMGET", "HGETALL", "HKEYS", "HVALS", "HLEN", "HEXISTS", "HSCAN", "HSTRLEN", "LRANGE", "LLEN", "LINDEX", "LPOS",
    "SMEMBERS", "SISMEMBER", "SMISMEMBER", "SCARD", "SSCAN", "SRANDMEMBER", "SINTER", "SUNION", "SDIFF", "ZRANGE", "ZREVRANGE",
    "ZRANGEBYSCORE", "ZREVRANGEBYSCORE", "ZSCORE", "ZMSCORE", "ZCARD", "ZCOUNT", "ZRANK", "ZREVRANK", "ZSCAN", "XRANGE",
    "XREVRANGE", "XLEN", "XINFO", "XREAD", "MEMORY", "OBJECT", "DUMP", "SELECT", "TIME", "LASTSAVE", "ROLE",
    "BITCOUNT", "GETBIT", "PFCOUNT", "GEOPOS", "GEODIST", "GEOSEARCH", "JSON.GET", "JSON.TYPE",
    "JSON.MGET", "JSON.STRLEN", "JSON.ARRLEN", "JSON.OBJKEYS", "JSON.OBJLEN", "JSON.RESP", "DBSIZE", "LOLWUT",
  )
  /** The commands whose subcommands all read. */
  private val REDIS_READ_ALL = setOf("PUBSUB", "COMMAND", "LATENCY")
  private val REDIS_READ_SUBCOMMANDS = setOf(
    "CLIENT LIST", "CLIENT INFO", "CLIENT GETNAME", "CLIENT ID", "SLOWLOG GET", "SLOWLOG LEN", "CONFIG GET", "SCRIPT EXISTS",
    "FUNCTION LIST", "ACL WHOAMI", "CLUSTER INFO", "CLUSTER NODES", "CLUSTER SLOTS", "CLUSTER SHARDS",
  )
  private val MONGO_WRITE = Regex(
    """\.(insert\w*|update\w*|delete\w*|replace\w*|drop\w*|create\w*|rename\w*|bulkWrite|findOneAnd\w+|remove|runCommand|adminCommand|killOp)\s*\(|\${"$"}out\b|\${"$"}merge\b""",
  )
  private val ELASTIC_READ_ENDPOINTS = listOf("_search", "_count", "_msearch", "_mget", "_validate/query", "_explain", "_field_caps")
  private val KAFKA_READS = setOf("topics", "describe", "consume", "groups", "lag")
}
