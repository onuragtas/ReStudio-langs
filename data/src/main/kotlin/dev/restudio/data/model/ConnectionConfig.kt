package dev.restudio.data.model

import dev.restudio.data.api.DataAdapter
import dev.restudio.data.api.DataSession
import dev.restudio.data.cassandra.CassandraAdapter
import dev.restudio.data.elastic.ElasticAdapter
import dev.restudio.data.jdbc.JdbcAdapter
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.kafka.KafkaAdapter
import dev.restudio.data.mongo.MongoAdapter
import dev.restudio.data.redis.RedisAdapter
import dev.restudio.data.ssh.SshTunnel
import dev.restudio.data.ssh.TunneledSession

/**
 * The kinds of data source. Each kind gives the fields of the connection dialog and the adapter.
 *
 * [displayName] is a product name, so it is not localized.
 */
enum class DataKind(
  val displayName: String,
  val defaultPort: Int,
  val usesFile: Boolean = false,
  /** The schemes that [ConnectionConfig.url] can start with. Empty means that the kind has no URL field. */
  val urlSchemes: List<String> = emptyList(),
  /** True when the host field takes a comma-separated list of the cluster nodes. */
  val multiHost: Boolean = false,
) {
  POSTGRESQL("PostgreSQL", 5432, urlSchemes = listOf("jdbc:postgresql:")),
  MYSQL("MySQL / MariaDB", 3306, urlSchemes = listOf("jdbc:mysql:", "jdbc:mariadb:")),
  SQLITE("SQLite", 0, usesFile = true),
  REDIS("Redis", 6379, urlSchemes = listOf("redis://", "rediss://", "redis-sentinel://"), multiHost = true),
  MONGODB("MongoDB", 27017, urlSchemes = listOf("mongodb://", "mongodb+srv://")),
  KAFKA("Kafka", 9092, multiHost = true),
  ELASTICSEARCH("Elasticsearch / OpenSearch", 9200, multiHost = true),
  ORACLE("Oracle", 1521, urlSchemes = listOf("jdbc:oracle:")),
  SQLSERVER("SQL Server", 1433, urlSchemes = listOf("jdbc:sqlserver:")),
  CASSANDRA("Cassandra", 9042, multiHost = true);

  fun adapter(): DataAdapter = when (this) {
    POSTGRESQL -> JdbcAdapter(JdbcDialect.POSTGRESQL)
    MYSQL -> JdbcAdapter(JdbcDialect.MYSQL)
    SQLITE -> JdbcAdapter(JdbcDialect.SQLITE)
    REDIS -> RedisAdapter()
    MONGODB -> MongoAdapter()
    KAFKA -> KafkaAdapter()
    ELASTICSEARCH -> ElasticAdapter()
    ORACLE -> JdbcAdapter(JdbcDialect.ORACLE)
    SQLSERVER -> JdbcAdapter(JdbcDialect.SQLSERVER)
    CASSANDRA -> CassandraAdapter()
  }

  override fun toString(): String = displayName
}

/**
 * The settings of one connection. The password is not here: it is in the IDE password safe ([DataPasswords]).
 *
 * The fields are mutable with defaults, because the settings serializer needs that.
 */
class ConnectionConfig {
  var id: String = ""
  var name: String = ""
  var kind: DataKind = DataKind.POSTGRESQL
  var host: String = "localhost"
  var port: Int = DataKind.POSTGRESQL.defaultPort
  var database: String = ""
  var user: String = ""
  /** The database file, for a kind that [DataKind.usesFile]. */
  var file: String = ""

  /**
   * A connection URL, for a kind with [DataKind.urlSchemes]. When it is set, the adapter does not use [host], [port] and
   * [database]. The user and the password fields still apply when the URL has none.
   */
  var url: String = ""

  var tlsMode: TlsMode = TlsMode.DISABLE
  /** The CA certificates (PEM) for [TlsMode.VERIFY]. Empty means the system CAs. */
  var tlsCaFile: String = ""

  /** With an SSH tunnel, [host] and [port] are the database address as the SSH server sees it. */
  var sshEnabled: Boolean = false
  var sshHost: String = ""
  var sshPort: Int = 22
  var sshUser: String = ""
  /** The private key file. Empty means password authentication. */
  var sshKeyFile: String = ""
  /** An optional jump host before the SSH server: `[user@]host[:port]`. */
  var sshJump: String = ""

  fun copy(): ConnectionConfig = ConnectionConfig().also {
    it.id = id; it.name = name; it.kind = kind; it.host = host; it.port = port
    it.database = database; it.user = user; it.file = file; it.url = url
    it.tlsMode = tlsMode; it.tlsCaFile = tlsCaFile
    it.sshEnabled = sshEnabled; it.sshHost = sshHost; it.sshPort = sshPort; it.sshUser = sshUser; it.sshKeyFile = sshKeyFile; it.sshJump = sshJump
  }

  /** True when the adapter uses [url] instead of the host fields. */
  val usesUrl: Boolean get() = url.isNotBlank() && kind.urlSchemes.isNotEmpty()

  /**
   * The nodes in the host field. A kind with [DataKind.multiHost] takes `host1:port1,host2`. A node without a port gets
   * [port].
   */
  fun endpoints(): List<Pair<String, Int>> = parseEndpoints(host, port)

  /** True when the connection goes through an SSH tunnel. A file database has no tunnel. */
  val usesSsh: Boolean get() = sshEnabled && !kind.usesFile && sshHost.isNotEmpty()

  /** The text after the name in the tree, for example `localhost:5432/shop`. */
  fun location(): String = when {
    kind.usesFile -> file
    usesUrl -> hidePassword(url.trim())
    else -> (if (host.contains(',')) host else "$host:$port") + (if (database.isNotEmpty()) "/$database" else "") + (if (usesSsh) " via $sshHost" else "")
  }

  companion object {
    /** Splits `host1:port1, host2` into the hosts and their ports. An IPv6 address must be in brackets with a port. */
    fun parseEndpoints(text: String, defaultPort: Int): List<Pair<String, Int>> =
      text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { node ->
        val colon = node.lastIndexOf(':')
        val port = if (colon > 0 && node.indexOf(':') == colon || node.startsWith("[")) node.substring(colon + 1).toIntOrNull() else null
        if (port != null) node.substring(0, colon).removeSurrounding("[", "]") to port else node.removeSurrounding("[", "]") to defaultPort
      }

    /** Replaces the password in `scheme://user:password@host` with `***`. */
    fun hidePassword(url: String): String = url.replace(Regex("""(://[^/@:]*):[^/@]*@""")) { it.groupValues[1] + ":***@" }
  }
}

/** Opens a session for [config], through its SSH tunnel when it has one. The call blocks, so do not call it on the EDT. */
object DataConnector {
  fun connect(config: ConnectionConfig, password: String?, sshSecret: String?): DataSession {
    if (!config.usesSsh) return config.kind.adapter().connect(config, password)
    // The tunnel forwards one address. A URL or a node list can name other addresses.
    require(!config.usesUrl && config.endpoints().size <= 1) { dev.restudio.data.DataBundle.message("ssh.error.cluster") }
    val tunnel = SshTunnel.open(config, sshSecret, config.host, config.port)
    try {
      val local = config.copy().also { it.host = "127.0.0.1"; it.port = tunnel.localPort }
      return TunneledSession(config.kind.adapter().connect(local, password), tunnel)
    }
    catch (e: Exception) {
      tunnel.close()
      throw e
    }
  }
}
