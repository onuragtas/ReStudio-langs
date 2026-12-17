package dev.restudio.data.net

import dev.restudio.data.DataBundle
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** A SOCKS 5 proxy or an HTTP proxy. An empty [user] means no login. */
data class ProxyAddress(val route: NetworkRoute, val host: String, val port: Int, val user: String, val password: String) {
  override fun toString(): String = "$host:$port"
}

/**
 * A port on this computer whose connections go through [proxy] to one server. So each driver works with a proxy, also one
 * that has no setting for it. The proxy finds the address of the server name.
 */
class ProxyForward(private val proxy: ProxyAddress, private val targetHost: String, private val targetPort: Int) : Tunnel {
  private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
  private val sockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()

  override val localPort: Int get() = server.localPort

  init {
    try {
      // The first connection tells about a wrong proxy or a wrong password at once. The drivers only see a closed port.
      connect().close()
    }
    catch (e: Exception) {
      server.close()
      throw e
    }
    thread(name = "ReStudio proxy", isDaemon = true) {
      while (true) {
        val client = try {
          server.accept()
        }
        catch (_: IOException) {
          break
        }
        thread(name = "ReStudio proxy connection", isDaemon = true) { forward(client) }
      }
    }
  }

  private fun forward(client: Socket) {
    sockets += client
    val remote = try {
      connect()
    }
    catch (_: IOException) {
      client.close()
      sockets -= client
      return
    }
    sockets += remote
    if (server.isClosed) close()
    val back = thread(name = "ReStudio proxy answer", isDaemon = true) { copy(remote, client) }
    copy(client, remote)
    back.join()
    for (socket in listOf(client, remote)) {
      socket.close()
      sockets -= socket
    }
  }

  private fun copy(from: Socket, to: Socket) {
    try {
      from.getInputStream().transferTo(to.getOutputStream())
      // The other direction can still have data.
      to.shutdownOutput()
    }
    catch (_: IOException) {
      from.close()
      to.close()
    }
  }

  /** A connection to the server through the proxy. */
  private fun connect(): Socket {
    val socket = Socket()
    try {
      socket.tcpNoDelay = true
      socket.connect(InetSocketAddress(proxy.host, proxy.port), TIMEOUT_MILLIS)
      socket.soTimeout = TIMEOUT_MILLIS
      if (proxy.route == NetworkRoute.SOCKS) socks(socket) else http(socket)
      socket.soTimeout = 0
      return socket
    }
    catch (e: IOException) {
      socket.close()
      throw IOException(DataBundle.message("net.error.proxy", proxy.toString(), e.message ?: e.javaClass.simpleName), e)
    }
  }

  /** The handshake of RFC 1928, and the login of RFC 1929. */
  private fun socks(socket: Socket) {
    val out = socket.getOutputStream()
    val input = DataInputStream(socket.getInputStream())
    val login = proxy.user.isNotEmpty()
    out.write(if (login) byteArrayOf(5, 2, 0, 2) else byteArrayOf(5, 1, 0))
    if (input.readByte().toInt() != 5) throw IOException(DataBundle.message("net.error.not.socks"))
    when (input.readByte().toInt()) {
      0 -> Unit
      2 -> {
        val user = proxy.user.toByteArray()
        val password = proxy.password.toByteArray()
        if (user.size > 255 || password.size > 255) throw IOException(DataBundle.message("net.error.login"))
        out.write(byteArrayOf(1, user.size.toByte()) + user + byteArrayOf(password.size.toByte()) + password)
        input.readByte()
        if (input.readByte().toInt() != 0) throw IOException(DataBundle.message("net.error.login"))
      }
      else -> throw IOException(DataBundle.message("net.error.login"))
    }
    val name = targetHost.toByteArray()
    out.write(byteArrayOf(5, 1, 0, 3, name.size.toByte()) + name + byteArrayOf((targetPort shr 8).toByte(), targetPort.toByte()))
    input.readByte()
    val reply = input.readByte().toInt()
    if (reply != 0) throw IOException(DataBundle.message("net.error.target", "$targetHost:$targetPort", "SOCKS $reply"))
    input.readByte()
    val address = when (input.readByte().toInt()) {
      1 -> 4
      4 -> 16
      else -> input.readUnsignedByte()
    }
    input.readNBytes(address + 2)
  }

  private fun http(socket: Socket) {
    val target = if (':' in targetHost) "[$targetHost]:$targetPort" else "$targetHost:$targetPort"
    val login = if (proxy.user.isEmpty()) "" else "Proxy-Authorization: Basic ${Base64.getEncoder().encodeToString("${proxy.user}:${proxy.password}".toByteArray())}\r\n"
    socket.getOutputStream().write("CONNECT $target HTTP/1.1\r\nHost: $target\r\n$login\r\n".toByteArray())
    val status = line(socket.getInputStream())
    while (line(socket.getInputStream()).isNotEmpty()) continue
    val code = status.split(' ').getOrNull(1)?.toIntOrNull()
    if (code == 407) throw IOException(DataBundle.message("net.error.login"))
    if (code == null || code !in 200..299) throw IOException(DataBundle.message("net.error.target", target, status.take(200)))
  }

  /** Reads no byte after the line, because the next bytes are from the server. */
  private fun line(input: InputStream): String {
    val text = StringBuilder()
    while (text.length < 8000) {
      val byte = input.read()
      if (byte < 0) throw IOException(DataBundle.message("net.error.closed"))
      if (byte == '\n'.code) return text.toString().trimEnd('\r')
      text.append(byte.toChar())
    }
    throw IOException(DataBundle.message("net.error.closed"))
  }

  override fun close() {
    server.close()
    sockets.forEach { runCatching { it.close() } }
  }

  private companion object {
    const val TIMEOUT_MILLIS = 15_000
  }
}
