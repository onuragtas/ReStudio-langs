package dev.restudio.data.model

import dev.restudio.data.api.DataAdapter
import dev.restudio.data.api.DataSession
import dev.restudio.data.jdbc.JdbcAdapter
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.mongo.MongoAdapter
import dev.restudio.data.redis.RedisAdapter
import dev.restudio.data.ssh.SshTunnel
import dev.restudio.data.ssh.TunneledSession

/**
 * The kinds of data source. Each kind gives the fields of the connection dialog and the adapter.
 *
 * [displayName] is a product name, so it is not localized.
 */
enum class DataKind(val displayName: String, val defaultPort: Int, val usesFile: Boolean = false) {
  POSTGRESQL("PostgreSQL", 5432),
  MYSQL("MySQL / MariaDB", 3306),
  SQLITE("SQLite", 0, usesFile = true),
  REDIS("Redis", 6379),
  MONGODB("MongoDB", 27017);

  fun adapter(): DataAdapter = when (this) {
    POSTGRESQL -> JdbcAdapter(JdbcDialect.POSTGRESQL)
    MYSQL -> JdbcAdapter(JdbcDialect.MYSQL)
    SQLITE -> JdbcAdapter(JdbcDialect.SQLITE)
    REDIS -> RedisAdapter()
    MONGODB -> MongoAdapter()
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

  /** With an SSH tunnel, [host] and [port] are the database address as the SSH server sees it. */
  var sshEnabled: Boolean = false
  var sshHost: String = ""
  var sshPort: Int = 22
  var sshUser: String = ""
  /** The private key file. Empty means password authentication. */
  var sshKeyFile: String = ""

  fun copy(): ConnectionConfig = ConnectionConfig().also {
    it.id = id; it.name = name; it.kind = kind; it.host = host; it.port = port
    it.database = database; it.user = user; it.file = file
    it.sshEnabled = sshEnabled; it.sshHost = sshHost; it.sshPort = sshPort; it.sshUser = sshUser; it.sshKeyFile = sshKeyFile
  }

  /** True when the connection goes through an SSH tunnel. A file database has no tunnel. */
  val usesSsh: Boolean get() = sshEnabled && !kind.usesFile && sshHost.isNotEmpty()

  /** The text after the name in the tree, for example `localhost:5432/shop`. */
  fun location(): String =
    if (kind.usesFile) file else "$host:$port" + (if (database.isNotEmpty()) "/$database" else "") + (if (usesSsh) " via $sshHost" else "")
}

/** Opens a session for [config], through its SSH tunnel when it has one. The call blocks, so do not call it on the EDT. */
object DataConnector {
  fun connect(config: ConnectionConfig, password: String?, sshSecret: String?): DataSession {
    if (!config.usesSsh) return config.kind.adapter().connect(config, password)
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
