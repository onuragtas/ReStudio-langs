package dev.restudio.data.discover

import dev.restudio.data.model.DataKind

/** One `key = value` of a settings file or of code. [prefix] and [key] are the lower-case words of the name. */
internal class Setting(val words: List<String>, val value: String?, val start: Int, val end: Int)

/** The place that holds the settings of a group. */
internal class GroupScope(
  /** The kind that the call or the key before the bracket names: `redis.NewClient(...)`, `"mysql" => [...]`. */
  val headKind: DataKind? = null,
  /** The kind of an outer bracket. It is a weaker sign than [headKind]. */
  val outerKind: DataKind? = null,
  /** The only kind that the file names. It is the weakest sign. */
  val fileKind: DataKind? = null,
  /** True for the arguments of a call that connects. Then the host can be absent and means this computer. */
  val call: Boolean = false,
)

internal class FoundTarget(val target: Target, val start: Int, val end: Int)

/**
 * Finds the connections in a list of settings. Settings with the same words before the field belong together:
 * `DB_HOST`, `DB_PORT` and `DB_USER`, or `spring.datasource.url` and `spring.datasource.username`.
 */
internal object SettingGroups {
  private enum class Field { URL, HOST, NODES, PORT, DATABASE, NAME, USER, PASSWORD, KIND }

  private val ONE_WORD: Map<String, Field> = buildMap {
    fun add(field: Field, vararg words: String) = words.forEach { put(it, field) }
    add(Field.URL, "url", "uri", "dsn", "jdbcurl")
    add(Field.HOST, "host", "hostname", "server", "servername", "addr", "address")
    add(Field.NODES, "brokers", "broker", "nodes", "node", "hosts", "uris", "addresses", "servers", "bootstrapservers", "contactpoints")
    add(Field.PORT, "port", "portnumber")
    add(Field.DATABASE, "database", "dbname", "databasename", "db", "keyspace")
    add(Field.NAME, "name")
    add(Field.USER, "user", "username", "uid", "login")
    add(Field.PASSWORD, "password", "passwd", "pass", "pwd", "passwort")
    add(Field.KIND, "driver", "type", "engine", "dialect", "client", "adapter", "connection", "dbdriver", "provider")
  }
  private val TWO_WORDS: Map<String, Field> = mapOf(
    "bootstrap servers" to Field.NODES, "contact points" to Field.NODES, "broker list" to Field.NODES,
    "connection string" to Field.URL, "jdbc url" to Field.URL, "host name" to Field.HOST, "user name" to Field.USER, "user id" to Field.USER,
    "server name" to Field.HOST, "pass word" to Field.PASSWORD,
  )

  private val SERVER = setOf(Field.URL, Field.HOST, Field.NODES)

  private class Group(val prefix: String) {
    val fields = LinkedHashMap<Field, Setting>()
  }

  fun find(settings: List<Setting>, scope: GroupScope): List<FoundTarget> {
    val open = LinkedHashMap<String, Group>()
    val groups = ArrayList<Group>()
    for (setting in settings) {
      val (field, length) = field(setting.words) ?: continue
      val prefix = setting.words.dropLast(length).joinToString(" ")
      var group = open[prefix]
      // A second host with the same name starts the next connection of the file.
      if (group == null || field in group.fields) {
        group = Group(prefix)
        open[prefix] = group
        groups += group
      }
      group.fields[field] = setting
    }
    // { host, user, password, dbName }: the name of the database has its own prefix.
    for (group in groups) {
      if (Field.DATABASE in group.fields || Field.NAME in group.fields || Field.HOST !in group.fields) continue
      val base = group.prefix
      val other = groups.firstOrNull { it.prefix in setOf("$base db".trim(), "$base database".trim()) && it.fields.keys == setOf(Field.NAME) } ?: continue
      group.fields[Field.DATABASE] = other.fields.getValue(Field.NAME)
    }
    // spring.data.redis.password belongs to spring.data.redis.cluster.nodes.
    for (group in groups) {
      if (Field.PASSWORD in group.fields || Field.HOST !in group.fields && Field.NODES !in group.fields) continue
      val parent = groups.filter { Field.PASSWORD in it.fields && it.fields.keys.none { field -> field in SERVER } && KindWords.of(it.prefix) != null && group.prefix.startsWith(it.prefix + " ") }
                     .maxByOrNull { it.prefix.length } ?: continue
      for (field in listOf(Field.USER, Field.PASSWORD)) parent.fields[field]?.let { group.fields.putIfAbsent(field, it) }
    }
    return groups.mapNotNull { target(it, scope) }
  }

  private fun field(words: List<String>): Pair<Field, Int>? {
    if (words.size >= 2) TWO_WORDS[words.takeLast(2).joinToString(" ")]?.let { return it to 2 }
    return ONE_WORD[words.lastOrNull() ?: return null]?.let { it to 1 }
  }

  private fun target(group: Group, scope: GroupScope): FoundTarget? {
    fun value(field: Field): String? = group.fields[field]?.value
    val user = value(Field.USER).orEmpty()
    val password = value(Field.PASSWORD)
    val prefixKind = KindWords.of(group.prefix)
    val named = value(Field.KIND)?.let(KindWords::of) ?: prefixKind ?: scope.headKind

    for (field in listOf(Field.URL, Field.HOST, Field.NODES)) {
      val setting = group.fields[field] ?: continue
      val target = ConnectionText.parse(setting.value ?: continue, named ?: scope.fileKind) ?: continue
      if (target.user.isEmpty()) target.user = user
      if (target.password == null) target.password = password
      return ConnectionText.clean(target)?.let { FoundTarget(it, setting.start, setting.end) }
    }

    val database = value(Field.DATABASE) ?: value(Field.NAME).orEmpty()
    val port = value(Field.PORT)?.toIntOrNull()
    if (named == DataKind.SQLITE) {
      val setting = group.fields[Field.DATABASE] ?: group.fields[Field.NAME] ?: return null
      return ConnectionText.clean(Target(DataKind.SQLITE, file = database))?.let { FoundTarget(it, setting.start, setting.end) }
    }
    val server = group.fields[Field.HOST] ?: group.fields[Field.NODES]
               ?: group.fields[Field.URL]?.takeIf { named == DataKind.ELASTICSEARCH }
    if (server == null) {
      // psycopg2.connect(dbname="shop", user="app"): the driver uses this computer.
      if (!scope.call || scope.headKind == null || scope.headKind.multiHost || database.isEmpty() || user.isEmpty()) return null
      val first = group.fields.values.first()
      return ConnectionText.clean(Target(scope.headKind, "localhost", port, database, user, password))?.let { FoundTarget(it, first.start, first.end) }
    }
    val text = server.value?.trim()?.ifEmpty { null } ?: return null
    val http = text.startsWith("http://") || text.startsWith("https://")
    val (host, hostPort) = if (http || ',' in text) text to null else ConnectionText.split(text) ?: return null
    val realPort = port ?: hostPort
    val kind = named
               ?: scope.outerKind?.takeIf { realPort == null || realPort == it.defaultPort || database.isNotEmpty() }
               ?: KindWords.ofPort(realPort)
               ?: scope.fileKind?.takeIf { group.fields.containsKey(Field.DATABASE) || group.fields.containsKey(Field.NAME) && user.isNotEmpty() }
               ?: return null
    if (http && (kind != DataKind.ELASTICSEARCH || !text.split(',').all(LiteralNodes::isElastic))) return null
    if (',' in text && !kind.multiHost) return null
    // `redis.address = "0.0.0.0"` with a web port is a server setting of the program.
    if (kind == DataKind.KAFKA && group.fields.containsKey(Field.HOST) && realPort == null) return null
    val target = Target(kind, host, realPort, if (kind == DataKind.KAFKA || kind == DataKind.ELASTICSEARCH) "" else database, user, password)
    if (kind == DataKind.REDIS && database.toIntOrNull() == null) target.database = ""
    return ConnectionText.clean(target)?.let { FoundTarget(it, server.start, server.end) }
  }
}

/** Finds the server lists: `"localhost:9092"`, `"http://localhost:9200"`. */
internal object LiteralNodes {
  private val NODES = Regex("""^[A-Za-z0-9_.-]+:(\d{2,5})(?:,\s*[A-Za-z0-9_.-]+:\d{2,5})*$""")
  private val HTTP = Regex("""^https?://[A-Za-z0-9_.-]+(?::(\d+))?/?$""")
  private val KINDS = setOf(DataKind.KAFKA, DataKind.REDIS, DataKind.CASSANDRA, DataKind.ELASTICSEARCH)

  fun isNode(text: String): Boolean = NODES.matches(text.trim())

  fun isElastic(url: String): Boolean {
    val match = HTTP.find(url.trim()) ?: return false
    val port = match.groupValues[1].toIntOrNull()
    return if (port == null) url.contains("elastic") || url.contains("opensearch") else port in 9200..9299
  }

  /** [near] is the kind that the code before the text names. */
  fun parse(text: String, near: DataKind?): Target? {
    val value = text.trim()
    if (value.split(',').all { isElastic(it) }) return ConnectionText.clean(Target(DataKind.ELASTICSEARCH, value))
    val port = NODES.find(value)?.groupValues?.get(1)?.toInt() ?: return null
    val kind = near?.takeIf { it in KINDS } ?: KindWords.ofPort(port)?.takeIf { it in KINDS } ?: return null
    // Another port of the same product, for example the JMX port of Kafka, is not a server of it.
    if (near != null && port in setOf(80, 443, 8080, 8081, 8083, 3000)) return null
    val target = if (',' in value) Target(kind, value) else Target(kind, value.substringBefore(':'), port)
    return ConnectionText.clean(target)
  }
}
