package dev.restudio.data.consul

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataAdapter
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.TlsMode
import dev.restudio.data.model.TlsSupport
import dev.restudio.data.ssh.TunneledSession
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.util.Base64
import javax.net.ssl.HttpsURLConnection

/**
 * Connects to the key/value store of Consul through its HTTP API. The session only reads.
 *
 * The password is the ACL token. With a user, the user and the password go as HTTP basic authentication, for a proxy
 * before Consul.
 */
class ConsulAdapter : DataAdapter {
  override fun connect(config: ConnectionConfig, password: String?): DataSession {
    val address = ConsulAddress.of(config.host, config.port, config.tlsMode != TlsMode.DISABLE)
    val headers = when {
      password.isNullOrEmpty() -> emptyMap()
      config.user.isEmpty() -> mapOf("X-Consul-Token" to password)
      else -> mapOf("Authorization" to "Basic " + Base64.getEncoder().encodeToString("${config.user}:$password".toByteArray()))
    }
    val session = ConsulSession(ConsulClient(address.base, config.database.trim().ifEmpty { address.datacenter }, headers, config.tlsMode, config.tlsCaFile))
    session.check()
    return session
  }
}

/** The address of a Consul server. [datacenter] is empty for the datacenter of the server. */
data class ConsulAddress(val base: String, val datacenter: String) {
  companion object {
    /**
     * Reads the host field: a host name, a URL, or the address of a page of the Consul UI, for example
     * `https://consul.example.com/ui/dc1/kv/team/`. A URL has its own port, so [port] applies only to a host name.
     */
    fun of(host: String, port: Int, tls: Boolean): ConsulAddress {
      val text = host.trim()
      if ("://" !in text) {
        val (name, realPort) = ConnectionConfig.parseEndpoints(text, port).firstOrNull() ?: error(DataBundle.message("consul.error.host"))
        return ConsulAddress("${if (tls) "https" else "http"}://${if (':' in name) "[$name]" else name}:$realPort", "")
      }
      val uri = URI.create(text.substringBefore('?').substringBefore('#').replace(" ", "%20"))
      require(uri.scheme in setOf("http", "https") && !uri.rawAuthority.isNullOrEmpty()) { DataBundle.message("consul.error.host") }
      val path = uri.rawPath.orEmpty().trimEnd('/') + "/"
      val ui = path.indexOf("/ui/")
      return ConsulAddress("${uri.scheme}://${uri.rawAuthority}" + (if (ui >= 0) path.substring(0, ui) else path.trimEnd('/')),
                           if (ui >= 0) path.substring(ui + 4).substringBefore('/') else "")
    }
  }
}

/** A small client of the Consul HTTP API. */
class ConsulClient(
  private val base: String,
  private val datacenter: String,
  private val headers: Map<String, String>,
  private val tlsMode: TlsMode,
  private val caFile: String,
) {
  // An https address without a TLS mode gets the safe mode, because the token goes over this connection.
  private val mode = if (tlsMode == TlsMode.DISABLE) TlsMode.VERIFY else tlsMode
  private val sslContext by lazy { TlsSupport.sslContext(mode, caFile) }

  /** The keys that start with [prefix]. With [level], only the next level: a deeper key gives its folder with a `/` at the end. */
  fun keys(prefix: String, level: Boolean): List<String> {
    val body = get(prefix, if (level) "keys&separator=%2F" else "keys") ?: return emptyList()
    return json(body).map { it.asString }
  }

  /** The bytes of the value of [key]. */
  fun value(key: String): ByteArray = get(key, "raw") ?: throw IllegalStateException(DataBundle.message("consul.error.missing", key))

  /** The values of all the keys that start with [prefix], by their key. A folder key has no value. */
  fun values(prefix: String): Map<String, ByteArray> {
    val body = get(prefix, "recurse") ?: return emptyMap()
    return json(body).map { it as JsonObject }.filter { !it.get("Key").asString.endsWith("/") }.associate { entry ->
      val value = entry.get("Value")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
      entry.get("Key").asString to Base64.getDecoder().decode(value)
    }
  }

  private fun json(body: ByteArray): JsonArray =
    runCatching { JsonParser.parseString(body.decodeToString()) }.getOrNull() as? JsonArray ?: throw IllegalStateException(DataBundle.message("consul.error.answer"))

  /** The body of `GET /v1/kv/[key]`, or null when Consul has no such key. */
  private fun get(key: String, query: String): ByteArray? {
    val path = key.split('/').joinToString("/") { encode(it) }
    val dc = if (datacenter.isEmpty()) "" else "&dc=" + encode(datacenter)
    val connection = URI.create("$base/v1/kv/$path?$query$dc").toURL().openConnection() as HttpURLConnection
    try {
      if (connection is HttpsURLConnection) {
        connection.sslSocketFactory = sslContext.socketFactory
        connection.hostnameVerifier = TlsSupport.hostnameVerifier(mode)
      }
      connection.connectTimeout = 10_000
      connection.readTimeout = 60_000
      // Java sends the headers of the request to the target of a redirect too. The token must stay with this server.
      connection.instanceFollowRedirects = false
      headers.forEach(connection::setRequestProperty)
      val status = connection.responseCode
      if (status == 404) return null
      if (status in 300..399) throw IllegalStateException(DataBundle.message("consul.error.redirect", status))
      if (status >= 400) {
        val text = connection.errorStream?.use { it.readBytes().decodeToString() }.orEmpty().trim().take(300)
        throw ConsulException(status, DataBundle.message("consul.error", status, text))
      }
      return connection.inputStream.use { it.readBytes() }
    }
    finally {
      connection.disconnect()
    }
  }

  private fun encode(text: String): String = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")
}

/** An error that the Consul server gave. */
class ConsulException(val status: Int, message: String) : IllegalStateException(message)

/** The tree shows the keys as folders and files. The names split at `/`, as in the Consul UI. */
class ConsulSession(private val client: ConsulClient) : DataSession {
  override val consoleExtension: String = "txt"

  /** Reads the top level. A token without the right to list it can still read its own folders, so that error does not count. */
  fun check() {
    try {
      client.keys("", level = true)
    }
    catch (e: ConsulException) {
      if (e.status != 403 || "Permission denied" !in e.message.orEmpty()) throw e
    }
  }

  override fun children(parent: DataNode?): List<DataNode> {
    val prefix = if (parent == null) "" else parent.path[PREFIX] ?: return emptyList()
    return client.keys(prefix, level = true).filter { it != prefix }.map { key ->
      val name = key.removePrefix(prefix).trimEnd('/')
      if (key.endsWith("/")) DataNode(NodeKind.FOLDER, name, mapOf(PREFIX to key)) else DataNode(NodeKind.KEY, name, mapOf(KEY to key), leaf = true)
    }.sortedWith(compareBy({ it.leaf }, { it.name.lowercase() }))
  }

  /** All the keys that start with [prefix], without the folder keys. */
  fun keys(prefix: String): List<String> = client.keys(prefix, level = false).filter { !it.endsWith("/") }

  fun value(key: String): ByteArray = client.value(key)

  /** The values of all the keys that start with [prefix], by their key. */
  fun values(prefix: String): Map<String, ByteArray> = client.values(prefix)

  /** Consul has no query language. The tree shows the values. */
  override fun execute(text: String): QueryResult = throw UnsupportedOperationException(DataBundle.message("consul.error.console"))

  override fun previewQuery(node: DataNode): String? = null

  override fun close() = Unit

  companion object {
    /** The key of a [DataNode] for a value. Redis uses other names, because its actions look for them. */
    const val KEY = "consulKey"
    const val PREFIX = "consulPrefix"
  }
}

/** The Consul session of this session, also behind an SSH tunnel. */
fun DataSession.consul(): ConsulSession? = when (this) {
  is ConsulSession -> this
  is TunneledSession -> delegate.consul()
  else -> null
}
