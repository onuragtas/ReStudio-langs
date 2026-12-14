package dev.restudio.data.discover

import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Hashtable
import javax.naming.Context
import javax.naming.NamingException
import javax.naming.directory.InitialDirContext

/** The result of a check of the server of a connection. The order is from the best to the worst. */
enum class Reachability {
  /** A server accepts a network connection at the address, or the database file exists. */
  REACHABLE,
  /** The computer answers, but no program listens on the port. */
  CLOSED,
  /** No answer in time. The server can be off, or it can need a VPN. */
  NO_ANSWER,
  /** The name of the host has no address here. */
  UNKNOWN_HOST,
  /** The settings have no address that the check can read. */
  NOT_CHECKED;

  /** True when a connection cannot work from this computer now. */
  val isUnreachable: Boolean get() = this == CLOSED || this == NO_ANSWER || this == UNKNOWN_HOST
}

/**
 * Opens and closes a network connection to the servers of a found connection. It sends no data: no user, no password and
 * no query. So a wrong password cannot lock an account.
 */
object ReachabilityCheck {
  const val TIMEOUT_MS: Int = 3000

  /** The best result of the servers of [config]: one node of a cluster is sufficient. The call blocks. */
  fun check(config: ConnectionConfig, timeoutMs: Int = TIMEOUT_MS): Reachability {
    if (config.kind.usesFile) return if (Files.isRegularFile(Path.of(config.file))) Reachability.REACHABLE else Reachability.UNKNOWN_HOST
    var best = Reachability.NOT_CHECKED
    val servers = servers(config) ?: return Reachability.UNKNOWN_HOST
    for ((host, port) in servers) {
      val result = connect(host, port, timeoutMs)
      if (result == Reachability.REACHABLE) return result
      if (result < best) best = result
    }
    return best
  }

  private fun connect(host: String, port: Int, timeoutMs: Int): Reachability = try {
    Socket().use { socket ->
      val address = InetSocketAddress(host, port)
      if (address.isUnresolved) throw UnknownHostException(host)
      socket.connect(address, timeoutMs)
    }
    Reachability.REACHABLE
  }
  catch (_: UnknownHostException) {
    Reachability.UNKNOWN_HOST
  }
  catch (_: ConnectException) {
    Reachability.CLOSED
  }
  catch (_: IOException) {
    Reachability.NO_ANSWER
  }
  catch (_: IllegalArgumentException) {
    Reachability.NOT_CHECKED
  }

  /** The hosts and the ports of [config]. Null means that the DNS record of a `mongodb+srv` URL does not exist. */
  internal fun servers(config: ConnectionConfig): List<Pair<String, Int>>? {
    val read = if (config.usesUrl) ConnectionText.parse(config.url.trim(), config.kind)?.toConfig() ?: config else config
    if (!read.usesUrl) return clean(read.host, read.port)
    val url = read.url.trim()
    if (url.startsWith("mongodb+srv:")) return srvRecords(UrlAddress.of(url).substringBefore(',').substringBefore(':'))
    if (read.kind == DataKind.ORACLE) {
      // `jdbc:oracle:thin:@host:1521:sid` has no slashes before the host.
      ORACLE_HOST.find(url)?.let { return listOf(it.groupValues[1] to (it.groupValues[2].toIntOrNull() ?: read.kind.defaultPort)) }
    }
    if ("//" !in url) return emptyList()
    // `host\instance` is a named instance of SQL Server.
    return clean(UrlAddress.of(url, read.kind.defaultPort).split(',').joinToString(",") { it.replace(Regex("""\\[^:]*"""), "") }, read.kind.defaultPort)
  }

  private fun clean(hosts: String, port: Int): List<Pair<String, Int>> =
    ConnectionConfig.parseEndpoints(hosts.replace(Regex("https?://|/[^,]*"), ""), port)

  private fun srvRecords(host: String): List<Pair<String, Int>>? {
    val settings = Hashtable<String, String>()
    settings[Context.INITIAL_CONTEXT_FACTORY] = "com.sun.jndi.dns.DnsContextFactory"
    settings["com.sun.jndi.dns.timeout.initial"] = "1000"
    settings["com.sun.jndi.dns.timeout.retries"] = "2"
    return try {
      val context = InitialDirContext(settings)
      try {
        val records = context.getAttributes("_mongodb._tcp.$host", arrayOf("SRV")).get("SRV") ?: return null
        // A record is "priority weight port target."
        (0 until records.size()).map { records.get(it).toString().split(' ') }.map { it[3].trimEnd('.') to it[2].toInt() }
      }
      finally {
        context.close()
      }
    }
    catch (_: NamingException) {
      null
    }
  }

  private val ORACLE_HOST = Regex("""@(?://)?([^:/@()]+)(?::(\d+))?""")
}
