package dev.restudio.data.discover

import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.TlsMode
import java.net.URLDecoder

/** The parts of a connection that a text names. [url] is set only when the fields cannot hold the connection. */
internal class Target(
  val kind: DataKind,
  var host: String = "",
  var port: Int? = null,
  var database: String = "",
  var user: String = "",
  var password: String? = null,
  var file: String = "",
  var url: String = "",
  var tls: TlsMode = TlsMode.DISABLE,
) {
  fun toConfig(): ConnectionConfig = ConnectionConfig().also {
    it.kind = kind
    it.host = host
    it.port = port ?: kind.defaultPort
    it.database = database
    it.user = user
    it.file = file
    it.url = url
    it.tlsMode = tls
  }
}

/** The names of the databases and the drivers in code and in settings. */
internal object KindWords {
  private val WORDS: Map<String, DataKind> = buildMap {
    fun add(kind: DataKind, vararg words: String) = words.forEach { put(it, kind) }
    add(DataKind.POSTGRESQL, "postgres", "postgresql", "pgsql", "postgis", "psycopg", "psycopg2", "asyncpg", "npgsql", "pgx", "pgxpool", "pg", "pq", "cnpg")
    add(DataKind.MYSQL, "mysql", "mysqli", "mysql2", "mariadb", "pymysql", "mysqldb", "aiomysql", "mysqlconnector")
    add(DataKind.SQLITE, "sqlite", "sqlite3", "aiosqlite")
    add(DataKind.REDIS, "redis", "ioredis", "jedis", "jedispool", "lettuce", "strictredis", "predis", "valkey")
    add(DataKind.MONGODB, "mongo", "mongodb", "mongoclient", "mongoose", "pymongo")
    add(DataKind.KAFKA, "kafka", "kafkajs", "sarama", "confluent")
    add(DataKind.ELASTICSEARCH, "elastic", "elasticsearch", "opensearch")
    add(DataKind.ORACLE, "oracle", "oracledb", "godror")
    add(DataKind.SQLSERVER, "mssql", "sqlserver", "sqlsrv", "tedious", "pymssql")
    add(DataKind.CASSANDRA, "cassandra", "scylla", "gocql")
  }

  /** Splits `dbHost`, `DB_HOST` and `db.host` into `db` and `host`. */
  fun words(name: String): List<String> =
    name.replace(Regex("([a-z0-9])([A-Z])"), "$1 $2").replace(Regex("([A-Z])([A-Z][a-z])"), "$1 $2")
      .split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }.map { it.lowercase() }

  /** The kind that [name] names. The last word wins: `django.db.backends.postgresql`. */
  fun of(name: String): DataKind? {
    for (part in name.split(Regex("[^A-Za-z0-9]+")).asReversed()) WORDS[part.lowercase()]?.let { return it }
    return words(name).asReversed().firstNotNullOfOrNull { WORDS[it] }
  }

  /**
   * The kind whose default port is [port]. Grafana is not in the guess: its port 3000 is also the usual port of a web
   * application, so a port alone does not name it.
   */
  fun ofPort(port: Int?): DataKind? = DataKind.entries.firstOrNull { it.defaultPort == port && port != 0 && it != DataKind.GRAFANA }

  /** The only kind that [text] names, or null when it names none or more than one. */
  fun onlyOne(text: String): DataKind? = Regex("[A-Za-z0-9]+").findAll(text).mapNotNullTo(HashSet()) { WORDS[it.value.lowercase()] }.singleOrNull()
}

/**
 * Reads the connection strings of the usual libraries: a URL, a JDBC URL, a PDO, a Go MySQL, a libpq and an ADO.NET
 * string. A part with the mark [UNKNOWN] comes from a variable that the scan cannot resolve.
 */
internal object ConnectionText {
  const val UNKNOWN: Char = '\u0001'

  private val URL = Regex("""^(jdbc:)?([A-Za-z][A-Za-z0-9]*)(?:\+([A-Za-z0-9]+))?://([^/?;\s]*)([^?\s]*)(?:\?(\S*))?$""")
  private val PDO = Regex("""^(mysql|pgsql|sqlsrv):(.*=.*)$""", RegexOption.IGNORE_CASE)
  private val GO_MYSQL = Regex("""^(?:([^:@/\s]*)(?::(\S*))?@)?tcp\(([^)\s]+)\)/([^?\s]*)(?:\?\S*)?$""")
  private val ORACLE = Regex("""^jdbc:oracle:(thin|oci):(?:([^/@\s]+)/([^@\s]*))?(@\S+)$""", RegexOption.IGNORE_CASE)
  private val HOST = Regex("""^(?:[A-Za-z0-9_](?:[A-Za-z0-9_.-]*[A-Za-z0-9_])?|\[[0-9a-fA-F:]+])$""")
  private val IPV4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
  /** The names that the documentation uses in place of a host. */
  private val EXAMPLE_HOSTS = setOf("host", "hostname", "server", "your_host", "your-host", "yourhost", "db_host", "0.0.0.0")

  /** The connection in [raw], or null when the text is not a connection string or has no real host. [hint] helps with an ADO.NET string. */
  fun parse(raw: String, hint: DataKind? = null): Target? {
    val text = raw.trim()
    if (text.length !in 8..2000) return null
    val target = oracle(text) ?: url(text) ?: pdo(text) ?: goMysql(text) ?: libpq(text) ?: ado(text, hint) ?: return null
    return clean(target)
  }

  /** Removes the unknown parts. Gives null when the server is unknown. */
  fun clean(target: Target): Target? {
    if (target.url.contains(UNKNOWN)) return null
    if (target.kind.usesFile) return target.takeIf { it.file.isNotEmpty() && UNKNOWN !in it.file && ":memory:" !in it.file }
    if (target.url.isEmpty()) {
      elasticFields(target)
      val hosts = target.host.split(',').map { it.trim() }
      if (hosts.any { !validNode(it) }) return null
      // Redis Sentinel has no data. Its URL needs the name of the master, so the user must type it.
      if (target.kind == DataKind.REDIS && (target.port == 26379 || hosts.any { it.endsWith(":26379") })) return null
    }
    if (UNKNOWN in target.database || target.database.startsWith("$")) target.database = ""
    if (UNKNOWN in target.user || target.user.startsWith("$")) target.user = ""
    val password = target.password
    if (password != null && (password.isEmpty() || UNKNOWN in password || password.startsWith("ENC(") || password.all { it == '*' } ||
                             password.matches(Regex("""\$[A-Za-z_]\w*""")))) target.password = null
    return target
  }

  /** One address goes into the host, the port and the TLS field. A list stays in the host field. */
  private fun elasticFields(target: Target) {
    if (target.kind != DataKind.ELASTICSEARCH || ',' in target.host || "://" !in target.host) return
    val secure = target.host.startsWith("https://")
    val (host, port) = split(target.host.substringAfter("://").trimEnd('/')) ?: return
    target.host = host
    target.port = port ?: if (secure) 443 else 80
    if (secure) target.tls = TlsMode.VERIFY
  }

  private fun validNode(node: String): Boolean {
    val bare = node.removePrefix("http://").removePrefix("https://").trimEnd('/')
    val port = Regex(""":(\d+)$""").find(bare)
    val host = if (port != null && !bare.endsWith("]")) bare.removeSuffix(port.value) else bare
    if (port != null && port.groupValues[1].toIntOrNull() !in 1..65535) return false
    return HOST.matches(host) && validHost(host)
  }

  fun validHost(host: String): Boolean {
    val name = host.lowercase()
    return HOST.matches(host) && name !in EXAMPLE_HOSTS && !Regex("""(^|\.)example\.(com|org|net)$""").containsMatchIn(name) && (name.any { it.isLetter() } || IPV4.matches(name) || name.startsWith("["))
  }

  private fun url(text: String): Target? {
    if (text.startsWith("jdbc:sqlite:", ignoreCase = true)) return Target(DataKind.SQLITE, file = text.substring(12).substringBefore('?').removePrefix("file:"))
    if (text.startsWith("jdbc:sqlserver:", ignoreCase = true)) return sqlServerJdbc(text)
    val match = URL.find(text) ?: return null
    val (jdbc, scheme, _, authority, rawPath, query) = match.destructured
    val name = scheme.lowercase()
    val kind = when (name) {
      "postgres", "postgresql", "postgis", "pgsql" -> DataKind.POSTGRESQL
      "mysql", "mysql2", "mariadb" -> DataKind.MYSQL
      "sqlite", "sqlite3" -> DataKind.SQLITE
      "redis", "rediss", "valkey" -> DataKind.REDIS
      "mongodb", "mongo" -> DataKind.MONGODB
      "kafka" -> DataKind.KAFKA
      "elasticsearch", "opensearch" -> DataKind.ELASTICSEARCH
      "mssql", "sqlserver" -> DataKind.SQLSERVER
      "cassandra" -> DataKind.CASSANDRA
      else -> return null
    }
    if (kind.usesFile) {
      // SQLAlchemy: three slashes start a relative path, and four start an absolute path.
      return Target(kind, file = (authority + rawPath).removePrefix("/"))
    }
    val at = authority.lastIndexOf('@')
    val hosts = authority.substring(at + 1)
    val info = if (at < 0) "" else authority.substring(0, at)
    val params = query.split('&').filter { '=' in it }.associate { decode(it.substringBefore('=')) to decode(it.substringAfter('=')) }
    val user = decode(info.substringBefore(':')).ifEmpty { params["user"].orEmpty() }
    val password = if (':' in info) decode(info.substringAfter(':')) else params["password"]
    val database = decode(rawPath.removePrefix("/").substringBefore('/').substringBefore(';')).ifEmpty { params["database"].orEmpty() }
    if (hosts.isEmpty()) return null
    val target = Target(kind, user = user, password = password)
    if (kind == DataKind.MONGODB) return mongo(target, match.groupValues[3], hosts, database, query, params)
    val nodes = hosts.split(',')
    if (nodes.size > 1 && !kind.multiHost) {
      if (nodes.any { !validNode(it) }) return null
      // Only the URL field of the dialog takes more than one server here.
      target.url = jdbc + scheme + "://" + hosts + "/" + database + withoutSecrets(query)
      return target
    }
    if (nodes.size > 1) target.host = hosts
    else {
      val (host, port) = split(nodes.single()) ?: return null
      target.host = host
      target.port = port
    }
    target.database = database
    target.tls = tls(params, name == "rediss")
    return target
  }

  /** The user of a MongoDB URL logs in to the database of the URL, so the URL keeps `authSource`. */
  private fun mongo(target: Target, variant: String, hosts: String, database: String, query: String, params: Map<String, String>): Target? {
    val rest = withoutSecrets(query).removePrefix("?")
    val nodes = hosts.split(',')
    if (variant.isEmpty() && nodes.size == 1 && rest.isEmpty() && (target.user.isEmpty() || database.isEmpty())) {
      val (host, port) = split(nodes.single()) ?: return null
      target.host = host
      target.port = port
      target.database = database
      return target
    }
    if (nodes.any { !validNode(it) }) return null
    val name = database.takeIf { UNKNOWN !in it }.orEmpty()
    val source = if (target.user.isNotEmpty() && "authSource" !in params && name.isNotEmpty()) "authSource=$name" else ""
    val options = listOf(rest, source).filter { it.isNotEmpty() }.joinToString("&")
    target.url = "mongodb" + (if (variant.isEmpty()) "" else "+srv") + "://" + hosts + "/" + name + (if (options.isEmpty()) "" else "?$options")
    return target
  }

  private fun withoutSecrets(query: String): String {
    val kept = query.split('&').filter { it.isNotEmpty() && it.substringBefore('=').lowercase() !in setOf("user", "password") }
    return if (kept.isEmpty()) "" else "?" + kept.joinToString("&")
  }

  private fun tls(params: Map<String, String>, always: Boolean = false): TlsMode {
    val options = params.entries.associate { it.key.lowercase() to it.value.lowercase() }
    val mode = options["sslmode"] ?: options["ssl-mode"] ?: options["ssl_mode"]
    return when {
      mode != null && mode.startsWith("verify") -> TlsMode.VERIFY
      mode in setOf("require", "required", "trust") -> TlsMode.REQUIRE
      mode != null -> TlsMode.DISABLE
      always -> TlsMode.VERIFY
      options["ssl"] == "true" || options["usessl"] == "true" || options["tls"] in setOf("true", "skip-verify") -> TlsMode.REQUIRE
      else -> TlsMode.DISABLE
    }
  }

  private fun oracle(text: String): Target? {
    val match = ORACLE.find(text) ?: return null
    val (driver, user, password, address) = match.destructured
    if (UNKNOWN in address || '$' in address || '{' in address) return null
    return Target(DataKind.ORACLE, user = user, password = password.ifEmpty { null }, url = "jdbc:oracle:${driver.lowercase()}:$address")
  }

  private fun sqlServerJdbc(text: String): Target? {
    val rest = text.substringAfter("//", "")
    if (rest.isEmpty()) return null
    val options = semicolons(rest.substringAfter(';', ""))
    val server = rest.substringBefore(';').ifEmpty { options["servername"].orEmpty() }
    val (host, port) = split(server) ?: return null
    return Target(DataKind.SQLSERVER, host, port ?: options["portnumber"]?.toIntOrNull(), options["databasename"] ?: options["database"].orEmpty(),
                  options["user"] ?: options["username"].orEmpty(), options["password"], tls = sqlServerTls(options))
  }

  /** Since version 10 the drivers encrypt when the text does not say so. */
  private fun sqlServerTls(options: Map<String, String>): TlsMode = when {
    options["encrypt"]?.lowercase() in setOf("false", "no", "optional", "disable") -> TlsMode.DISABLE
    (options["trustservercertificate"] ?: "").lowercase() in setOf("true", "yes") -> TlsMode.REQUIRE
    options["encrypt"] != null -> TlsMode.VERIFY
    else -> TlsMode.DISABLE
  }

  private fun pdo(text: String): Target? {
    val match = PDO.find(text) ?: return null
    if (match.groupValues[2].startsWith("//")) return null
    val kind = KindWords.of(match.groupValues[1]) ?: return null
    val options = semicolons(match.groupValues[2])
    val (host, port) = split((options["host"] ?: options["server"] ?: return null).replace(',', ':')) ?: return null
    return Target(kind, host, options["port"]?.toIntOrNull() ?: port, options["dbname"] ?: options["database"].orEmpty(),
                  options["user"].orEmpty(), options["password"])
  }

  private fun goMysql(text: String): Target? {
    val (user, password, address, database) = (GO_MYSQL.find(text) ?: return null).destructured
    val (host, port) = split(address) ?: return null
    return Target(DataKind.MYSQL, host, port, database, user, password)
  }

  private val LIBPQ = Regex("""([a-z_]+)\s*=\s*('(?:[^'\\]|\\.)*'|\S+)""")

  private fun libpq(text: String): Target? {
    if (';' in text || "host=" !in text) return null
    val options = LIBPQ.findAll(text).associate { it.groupValues[1] to it.groupValues[2].removeSurrounding("'") }
    if (options.keys.none { it == "dbname" || it == "user" }) return null
    if (LIBPQ.replace(text, "").isNotBlank()) return null
    return Target(DataKind.POSTGRESQL, options["host"] ?: return null, options["port"]?.toIntOrNull(), options["dbname"].orEmpty(),
                  options["user"].orEmpty(), options["password"], tls = tls(options))
  }

  private fun ado(text: String, hint: DataKind?): Target? {
    if (';' !in text || '=' !in text || '\n' in text || text.startsWith("jdbc:")) return null
    val options = semicolons(text)
    fun any(vararg keys: String) = keys.firstNotNullOfOrNull { options[it] }
    val server = any("server", "datasource", "host", "address", "addr") ?: return null
    val user = any("userid", "uid", "user", "username")
    val database = any("database", "initialcatalog", "db")
    if (user == null && database == null) return null
    val kind = when {
      "host" in options && "username" in options -> DataKind.POSTGRESQL
      listOf("initialcatalog", "trustedconnection", "integratedsecurity", "trustservercertificate", "multipleactiveresultsets").any { it in options } ||
      ',' in server || server.startsWith("tcp:") -> DataKind.SQLSERVER
      hint == DataKind.POSTGRESQL || hint == DataKind.MYSQL || hint == DataKind.SQLSERVER -> hint
      options["port"]?.toIntOrNull()?.let(KindWords::ofPort) != null -> KindWords.ofPort(options["port"]?.toIntOrNull())!!
      "uid" in options || "sslmode" in options -> DataKind.MYSQL
      else -> DataKind.SQLSERVER
    }
    val (host, port) = split(server.removePrefix("tcp:").replace(',', ':')) ?: return null
    return Target(kind, if (host == "." || host == "(local)") "localhost" else host, options["port"]?.toIntOrNull() ?: port, database.orEmpty(), user.orEmpty(),
                  any("password", "pwd"), tls = if (kind == DataKind.SQLSERVER) sqlServerTls(options) else tls(options))
  }

  /** `Key = value;Other Key={a;b}`. The keys lose their spaces and their case. */
  private fun semicolons(text: String): Map<String, String> =
    Regex("""([^=;]+)=(\{(?:[^}]|}})*}|"[^"]*"|'[^']*'|[^;]*)""").findAll(text).associate {
      it.groupValues[1].filter { c -> c.isLetterOrDigit() }.lowercase() to
        it.groupValues[2].trim().let { v -> if (v.length > 1 && v.first() == '{' && v.last() == '}') v.substring(1, v.length - 1).replace("}}", "}") else v.trim('"', '\'') }
    }

  /** `host:port`, `[::1]:port` or a host. */
  fun split(node: String): Pair<String, Int?>? {
    val text = node.trim()
    if (text.isEmpty()) return null
    if (text.startsWith("[")) return text.substringBefore(']') + "]" to text.substringAfter("]:", "").toIntOrNull()
    if (':' !in text) return text to null
    // An unknown port gives the default port.
    return text.substringBefore(':') to text.substringAfter(':').toIntOrNull()
  }

  private fun decode(text: String): String =
    runCatching { URLDecoder.decode(text.replace("+", "%2B"), Charsets.UTF_8) }.getOrDefault(text)
}
