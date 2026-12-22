package dev.restudio.data.model

import dev.restudio.data.api.DataAdapter
import dev.restudio.data.api.DataSession
import dev.restudio.data.cassandra.CassandraAdapter
import dev.restudio.data.consul.ConsulAdapter
import dev.restudio.data.elastic.ElasticAdapter
import dev.restudio.data.graylog.GraylogAdapter
import dev.restudio.data.kibana.KibanaAdapter
import dev.restudio.data.jdbc.JdbcAdapter
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.kafka.KafkaAdapter
import dev.restudio.data.mongo.MongoAdapter
import dev.restudio.data.net.Credentials
import dev.restudio.data.net.Kerberos
import dev.restudio.data.net.LoginSource
import dev.restudio.data.net.NetworkRoute
import dev.restudio.data.net.Tunnels
import dev.restudio.data.redis.RedisAdapter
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
  /** False for a source without a query language. It has no console. */
  val hasConsole: Boolean = true,
) {
  POSTGRESQL("PostgreSQL", 5432, urlSchemes = listOf("jdbc:postgresql:", "postgresql://", "postgres://")),
  MYSQL("MySQL / MariaDB", 3306, urlSchemes = listOf("jdbc:mysql:", "jdbc:mariadb:", "mysql://", "mariadb://")),
  SQLITE("SQLite", 0, usesFile = true),
  REDIS("Redis", 6379, urlSchemes = listOf("redis://", "rediss://", "redis-sentinel://"), multiHost = true),
  MONGODB("MongoDB", 27017, urlSchemes = listOf("mongodb://", "mongodb+srv://")),
  KAFKA("Kafka", 9092, multiHost = true),
  ELASTICSEARCH("Elasticsearch / OpenSearch", 9200, multiHost = true),
  ORACLE("Oracle", 1521, urlSchemes = listOf("jdbc:oracle:")),
  SQLSERVER("SQL Server", 1433, urlSchemes = listOf("jdbc:sqlserver:")),
  CASSANDRA("Cassandra", 9042, multiHost = true),
  CONSUL("Consul", 8500, hasConsole = false),
  KIBANA("Kibana / OpenSearch Dashboards", 5601, multiHost = true),
  GRAYLOG("Graylog", 9000, multiHost = true, hasConsole = false),
  RABBITMQ("RabbitMQ", 15672, multiHost = true),
  GRAFANA("Grafana", 3000, hasConsole = false),
  KUBERNETES("Kubernetes", 0);

  /** True for a source that holds log records and opens them in the log view. */
  val hasLogs: Boolean get() = this == ELASTICSEARCH || this == KIBANA || this == GRAYLOG || this == GRAFANA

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
    CONSUL -> ConsulAdapter()
    KIBANA -> KibanaAdapter()
    GRAYLOG -> GraylogAdapter()
    RABBITMQ -> dev.restudio.data.rabbitmq.RabbitAdapter()
    GRAFANA -> dev.restudio.data.grafana.GrafanaAdapter()
    KUBERNETES -> dev.restudio.data.k8s.KubernetesAdapter()
  }

  override fun toString(): String = displayName
}

/**
 * The Java driver of a MongoDB connection. The modern driver needs MongoDB 4.0 or later. The legacy driver (3.12)
 * connects to MongoDB 3.x. [AUTO] tries the modern driver first and uses the legacy driver when the server is too old.
 */
enum class MongoDriver { AUTO, MODERN, LEGACY }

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

  /** The way to the server, apart from the SSH tunnel. */
  var route: NetworkRoute = NetworkRoute.DIRECT
  var proxyHost: String = ""
  var proxyPort: Int = 1080
  var proxyUser: String = ""

  /** The cluster of [NetworkRoute.KUBERNETES]. Empty means the current context and its namespace. */
  var kubeContext: String = ""
  var kubeNamespace: String = ""
  /** The kubeconfig file. Empty means the usual one of `kubectl`. */
  var kubeConfig: String = ""
  /** The target of the port forward: `service/NAME`, `pod/NAME`, or only the name of a service. */
  var kubeResource: String = ""

  /** The managed instance of [NetworkRoute.AWS_SSM]. [host] and [port] are the database address as the instance sees it. */
  var awsTarget: String = ""
  var awsProfile: String = ""
  var awsRegion: String = ""

  /** The id of another connection whose SSH, proxy and tunnel settings apply. Empty means the settings of this connection. */
  var networkOf: String = ""

  /** Where the password comes from. [loginReference] is the name of the secret or the command, and [loginField] a JSON field. */
  var login: LoginSource = LoginSource.PASSWORD
  var loginReference: String = ""
  var loginField: String = ""

  /** The environment of the connection. It gives the defaults of [color], [confirmWrites] and [readOnly]. */
  var connectionType: ConnectionType = ConnectionType.NONE

  /** A color as `#RRGGBB`. Empty means the color of [connectionType]. */
  var color: String = ""

  /** The folder of the connection in the tree. Empty means no folder. */
  var group: String = ""

  /** True when each change of data or schema asks the user first. */
  var confirmWrites: Boolean = false

  /** True when the IDE blocks each change of data or schema. */
  var readOnly: Boolean = false

  /** The time limit of one console statement in seconds. The console stops a statement that runs longer. 0 is no limit. */
  var queryTimeout: Int = 0

  /** The Java driver of a MongoDB connection. */
  var mongoDriver: MongoDriver = MongoDriver.AUTO

  /** True when the MCP server must never change the data or the schema of the connection, also when MCP writes are on. */
  var aiReadOnly: Boolean = false

  /** What the AI can see of the connection. */
  var aiAccess: dev.restudio.data.ai.AiAccess = dev.restudio.data.ai.AiAccess.DEFAULT

  /** True when an option of the Environment section has a value that is not the default, so the dialog opens the section. */
  val hasEnvironment: Boolean
    get() = connectionType != ConnectionType.NONE || color.isNotBlank() || group.isNotBlank() || confirmWrites || readOnly ||
            aiAccess != dev.restudio.data.ai.AiAccess.DEFAULT || aiReadOnly

  /** The number of rows of each table that the AI sees with [dev.restudio.data.ai.AiAccess.SAMPLE_ROWS]. */
  var aiSampleRows: Int = 5

  fun copy(): ConnectionConfig = ConnectionConfig().also {
    it.id = id; it.name = name; it.kind = kind; it.host = host; it.port = port
    it.database = database; it.user = user; it.file = file; it.url = url
    it.tlsMode = tlsMode; it.tlsCaFile = tlsCaFile
    it.takeNetwork(this); it.networkOf = networkOf
    it.awsProfile = awsProfile; it.awsRegion = awsRegion
    it.login = login; it.loginReference = loginReference; it.loginField = loginField
    it.connectionType = connectionType; it.color = color; it.group = group; it.confirmWrites = confirmWrites; it.readOnly = readOnly
    it.queryTimeout = queryTimeout; it.mongoDriver = mongoDriver
    it.aiAccess = aiAccess; it.aiSampleRows = aiSampleRows; it.aiReadOnly = aiReadOnly
  }

  /** Takes the SSH, the proxy and the tunnel settings of [other]. */
  fun takeNetwork(other: ConnectionConfig) {
    sshEnabled = other.sshEnabled; sshHost = other.sshHost; sshPort = other.sshPort; sshUser = other.sshUser
    sshKeyFile = other.sshKeyFile; sshJump = other.sshJump
    route = other.route; proxyHost = other.proxyHost; proxyPort = other.proxyPort; proxyUser = other.proxyUser
    kubeConfig = other.kubeConfig; kubeContext = other.kubeContext; kubeNamespace = other.kubeNamespace; kubeResource = other.kubeResource
    awsTarget = other.awsTarget
    // The profile can also belong to the login of this connection.
    if (route == NetworkRoute.AWS_SSM) { awsProfile = other.awsProfile; awsRegion = other.awsRegion }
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

  /** True when the driver connects to a port on this computer and not to the server. */
  val usesTunnel: Boolean get() = !kind.usesFile && (usesSsh || route != NetworkRoute.DIRECT)

  private val via: String get() = when {
    usesSsh -> " via $sshHost"
    kind.usesFile || route == NetworkRoute.DIRECT -> ""
    route == NetworkRoute.KUBERNETES -> " via $kubeResource"
    route == NetworkRoute.AWS_SSM -> " via $awsTarget"
    else -> " via $proxyHost"
  }

  /** The text after the name in the tree, for example `localhost:5432/shop`. */
  fun location(): String = when {
    kind.usesFile -> file
    usesUrl -> hidePassword(url.trim())
    else -> (if (host.contains(',') || host.contains("://")) host else "$host:$port") + (if (database.isNotEmpty()) "/$database" else "") + via
  }

  companion object {
    /** Splits `host1:port1, host2` into the hosts and their ports. An IPv6 address must be in brackets with a port. */
    fun parseEndpoints(text: String, defaultPort: Int): List<Pair<String, Int>> =
      text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { node ->
        val colon = node.lastIndexOf(':')
        val port = if (colon > 0 && node.indexOf(':') == colon || node.startsWith("[")) node.substring(colon + 1).toIntOrNull() else null
        if (port != null) node.substring(0, colon).removeSurrounding("[", "]") to port else node.removeSurrounding("[", "]") to defaultPort
      }

    /** Replaces the password in a connection URL with `***`. Each driver has its own form. */
    fun hidePassword(url: String): String = when {
      // ";password=…". Braces can hold a ";" in the password.
      url.startsWith("jdbc:sqlserver:", ignoreCase = true) ->
        url.replace(Regex("""(;\s*(?:password|pwd)\s*=)(?:\s*\{(?:[^}]|\}\})*\}|[^;]*)""", RegexOption.IGNORE_CASE)) { it.groupValues[1] + "***" }
      // "jdbc:oracle:thin:user/password@host"
      url.startsWith("jdbc:oracle:", ignoreCase = true) ->
        url.replace(Regex("""(jdbc:oracle:\w+:[^/@]+)/.*@""", RegexOption.IGNORE_CASE)) { it.groupValues[1] + "/***@" }
      // "scheme://user:password@host" and "?password=…"
      else -> url.replace(Regex("""(://[^/@:]*):[^/@]*@""")) { it.groupValues[1] + ":***@" }
        .replace(Regex("""([?&]password=)[^&]*""", RegexOption.IGNORE_CASE)) { it.groupValues[1] + "***" }
    }
  }
}

/** Opens a session for [config], through its tunnel when it has one. The call blocks, so do not call it on the EDT. */
object DataConnector {
  /** [proxyPassword] is null for a saved connection: the password safe has it. */
  fun connect(config: ConnectionConfig, password: String?, sshSecret: String?, proxyPassword: String? = null): DataSession {
    val shared = networkOwner(config)
    val (own, secret) = credentials(if (shared == null) config else config.copy().also { it.takeNetwork(shared) }, password)
    if (!own.usesTunnel) return open(own, secret)
    // The tunnel forwards one address. A URL or a node list can name other addresses.
    require(!own.usesUrl && own.endpoints().size <= 1) { dev.restudio.data.DataBundle.message("ssh.error.cluster") }
    // The ticket is for the name of the server, and the driver sees only this computer.
    require(own.login != LoginSource.KERBEROS) { dev.restudio.data.DataBundle.message("login.error.kerberos.tunnel") }
    val proxySecret = proxyPassword?.takeIf { shared == null } ?: (shared ?: own).id.takeIf { own.route.isProxy && it.isNotEmpty() }?.let(DataPasswords::getProxy)
    val tunnel = Tunnels.open(own, if (shared == null) sshSecret else DataPasswords.getSsh(shared.id), proxySecret)!!
    try {
      val local = own.copy().also { it.host = "127.0.0.1"; it.port = tunnel.localPort }
      return TunneledSession(open(local, secret), tunnel)
    }
    catch (e: Exception) {
      tunnel.close()
      throw e
    }
  }

  private fun open(config: ConnectionConfig, password: String?): DataSession {
    if (config.login != LoginSource.KERBEROS) return config.kind.adapter().connect(config, password)
    val subject = Kerberos.login()
    val named = if (config.user.isNotBlank() || config.kind == DataKind.ORACLE) config else config.copy().also { it.user = Kerberos.user(subject).orEmpty() }
    return Kerberos.run(subject) { config.kind.adapter().connect(named, null) }
  }

  /** The config and the password of the login source. A secret can name the user too. [stored] is the saved password. */
  fun credentials(config: ConnectionConfig, stored: String?): Pair<ConnectionConfig, String?> {
    if (config.login == LoginSource.PASSWORD) return config to stored
    val login = Credentials.read(config, stored)
    val user = login.user
    return (if (user == null || config.user.isNotBlank()) config else config.copy().also { it.user = user }) to login.password
  }

  /** The connection that has the network settings of [config], or null when [config] has its own. */
  private fun networkOwner(config: ConnectionConfig): ConnectionConfig? {
    if (config.networkOf.isEmpty() || config.kind.usesFile) return null
    var owner = config
    repeat(MAX_SHARES) {
      if (owner.networkOf.isEmpty()) return owner
      owner = DataConnections.getInstance().find(owner.networkOf) ?: error(dev.restudio.data.DataBundle.message("net.error.shared"))
    }
    error(dev.restudio.data.DataBundle.message("net.error.shared"))
  }

  /** The connections can point to each other. */
  private const val MAX_SHARES = 8
}
