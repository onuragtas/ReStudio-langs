package dev.restudio.data.discover

import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind

/** Why a found connection can need a check by the user. */
enum class FoundNote {
  NONE,
  /** A Docker Compose service that does not publish its port, so this computer cannot reach it. */
  NOT_PUBLISHED,
  /** A host name without a domain. It can be a name that only a Docker network knows. */
  CONTAINER_HOST,
}

/**
 * A connection that [ConnectionScanner] found in a text.
 *
 * [config] never holds the password, also not in its URL. [start] and [end] are the offsets of the text that names the
 * server.
 */
class FoundConnection(
  val config: ConnectionConfig,
  val password: String?,
  val start: Int,
  val end: Int,
  val note: FoundNote = FoundNote.NONE,
) {
  /** The identity of the connection without the password. It is stable between two scans. */
  val key: String
    get() = with(config) { listOf(kind.name, address(this), database, user).joinToString("|") }

  // A data class would print the password.
  override fun toString(): String = "${config.kind} ${config.location()}"

  companion object {
    private fun address(config: ConnectionConfig): String = when {
      config.kind.usesFile -> config.file
      config.usesUrl -> UrlAddress.of(config.url, config.kind.defaultPort)
      config.kind.multiHost ->
        ConnectionConfig.parseEndpoints(config.host.replace(Regex("https?://|/(?=,|$)"), ""), config.port).map { (host, port) -> "${normal(host)}:$port" }.sorted().joinToString(",")
      else -> "${normal(config.host)}:${config.port}"
    }

    internal fun normal(host: String): String = host.lowercase().let { if (it == "127.0.0.1" || it == "::1") "localhost" else it }

    /**
     * True when the two settings name the same database. An empty database matches each value, because the code often
     * names only the server. The user does not count: a person can save the connection with another user.
     */
    fun sameTarget(one: ConnectionConfig, other: ConnectionConfig): Boolean {
      if (one.kind != other.kind) return false
      val a = parts(one)
      val b = parts(other)
      fun matches(x: String, y: String) = x.isEmpty() || y.isEmpty() || x == y
      return a.address == b.address && matches(a.database, b.database)
    }

    private class Parts(val address: String, val database: String)

    /** A saved connection can have a URL where the found one has fields, so this reads the URL. */
    private fun parts(config: ConnectionConfig): Parts {
      val target = if (config.usesUrl) ConnectionText.parse(config.url.trim()) else null
      if (target == null) return Parts(address(config), config.database)
      val read = target.toConfig()
      return Parts(address(read), if (read.usesUrl) UrlAddress.database(read.url) else read.database)
    }
  }
}

/** The hosts of a URL that the import keeps as a URL. */
internal object UrlAddress {
  private val AUTHORITY = Regex("""^[^/]*?//([^/?;]*)""")

  fun of(url: String, defaultPort: Int = 0): String {
    val authority = AUTHORITY.find(url.trim())?.groupValues?.get(1)?.substringAfterLast('@') ?: return url.trim()
    // The order of the cluster nodes has no meaning. A +srv name has no port.
    val port = if ("+srv:" in url) 0 else defaultPort
    return authority.split(',').map { node ->
      FoundConnection.normal(node.substringBefore(':')) + ":" + node.substringAfter(':', port.toString())
    }.sorted().joinToString(",")
  }

  fun database(url: String): String = url.substringAfter("//").substringAfter('/', "").substringBefore('?').takeIf { !url.startsWith("jdbc:oracle", ignoreCase = true) }.orEmpty()
}
