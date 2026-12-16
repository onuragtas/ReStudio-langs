package dev.restudio.php.debug

import com.intellij.util.xml.dom.readXmlAsModel
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.URI
import java.util.Base64

/** What a PHP process tells about itself when it connects. */
data class XdebugRequest(
  /** The absolute path of the first script on the server. */
  val script: String,
  /** The value of `serverName` in the variable `PHP_IDE_CONFIG`. */
  val configuredServer: String? = null,
  /** `$_SERVER['SERVER_NAME']` and `$_SERVER['SERVER_PORT']`. */
  val serverName: String? = null,
  val serverPort: Int? = null,
  /** `$_SERVER['HTTP_HOST']`: the host and the port that the browser used. */
  val host: String? = null,
) {
  /** The name for the user and for a new server. */
  val displayName: String get() = configuredServer ?: serverName?.ifBlank { null } ?: host?.substringBefore(':')?.ifBlank { null } ?: "PHP CLI"
}

/**
 * One connection of Xdebug, in the DBGp protocol (https://xdebug.org/docs/dbgp).
 *
 * Xdebug sends `<length> NUL <xml> NUL`. The debugger sends `<command> NUL`.
 * The IDE asks the process for its server first. Then it gives the connection to a debug adapter with [relay].
 */
class XdebugConnection(private val socket: Socket) : Closeable {
  private val input = socket.getInputStream().buffered()
  private val output = socket.getOutputStream()
  private lateinit var greeting: ByteArray

  /** Reads the greeting of Xdebug, and asks PHP for the server of the request. */
  fun readRequest(): XdebugRequest {
    socket.soTimeout = TIMEOUT
    greeting = readPacket(input)
    val script = pathOf(readXmlAsModel(greeting).attributes["fileuri"].orEmpty())
    send(output, "eval -i 1 -- " + Base64.getEncoder().encodeToString(SERVER_QUESTION.toByteArray()))
    val answer = evaluated(readPacket(input))
    socket.soTimeout = 0
    return request(script, answer)
  }

  /** Lets the process run without a debugger. */
  fun detach() {
    runCatching { send(output, "detach -i 2") }
    close()
  }

  /**
   * Copies the messages between Xdebug and the [adapter] until one of them closes. It blocks.
   * With [stopAtFirstLine], the first `run` of the adapter becomes a step into the first line.
   */
  fun relay(adapter: Socket, stopAtFirstLine: Boolean, background: (() -> Unit) -> Unit) {
    adapter.use {
      val toAdapter = adapter.getOutputStream()
      writePacket(toAdapter, greeting)
      background {
        runCatching { input.copyTo(FlushingStream(toAdapter)) }
        runCatching { adapter.close() }
      }
      val commands = adapter.getInputStream().buffered()
      var stop = stopAtFirstLine
      try {
        while (true) {
          var command = readUntilZero(commands).decodeToString()
          if (stop && command.startsWith("run ")) {
            command = "step_into " + command.removePrefix("run ")
            stop = false
          }
          send(output, command)
        }
      }
      catch (_: IOException) {
        // One side closed the connection. This is the normal end.
      }
      finally {
        close()
      }
    }
  }

  override fun close() = socket.close()

  private class FlushingStream(private val target: OutputStream) : OutputStream() {
    override fun write(b: Int) = target.write(b)

    override fun write(b: ByteArray, off: Int, len: Int) {
      target.write(b, off, len)
      target.flush()
    }
  }

  companion object {
    private const val TIMEOUT = 10_000

    /** `getenv` has the variable of the process, and `$_SERVER` the one of a web server (`fastcgi_param`). */
    private const val SERVER_QUESTION = "implode(\"\\n\", [getenv('PHP_IDE_CONFIG') ?: (\$_SERVER['PHP_IDE_CONFIG'] ?? ''), " +
                                        "\$_SERVER['SERVER_NAME'] ?? '', \$_SERVER['SERVER_PORT'] ?? '', \$_SERVER['HTTP_HOST'] ?? ''])"

    internal fun request(script: String, answer: String?): XdebugRequest {
      val lines = answer.orEmpty().lines()
      fun line(i: Int) = lines.getOrNull(i)?.trim()?.ifEmpty { null }
      val configured = line(0)?.split('&')?.firstOrNull { it.startsWith("serverName=") }?.removePrefix("serverName=")
      return XdebugRequest(script, configured, line(1), line(2)?.toIntOrNull(), line(3))
    }

    internal fun evaluated(packet: ByteArray): String? {
      val property = readXmlAsModel(packet).children.firstOrNull { it.name == "property" } ?: return null
      val content = property.content.orEmpty()
      return if (property.attributes["encoding"] == "base64") Base64.getMimeDecoder().decode(content).decodeToString() else content
    }

    internal fun pathOf(uri: String): String = runCatching { URI(uri).path }.getOrNull() ?: uri.removePrefix("file://")

    internal fun readPacket(input: InputStream): ByteArray {
      val length = readUntilZero(input).decodeToString().toIntOrNull() ?: throw IOException("This is not a connection of Xdebug")
      if (length !in 0..MAX_PACKET) throw IOException("The packet of Xdebug is too long: $length")
      return input.readNBytes(length).also { if (it.size < length || input.read() != 0) throw EOFException() }
    }

    internal fun writePacket(output: OutputStream, xml: ByteArray) {
      output.write(xml.size.toString().toByteArray() + 0 + xml + 0)
      output.flush()
    }

    private fun send(output: OutputStream, command: String) {
      output.write(command.toByteArray() + 0)
      output.flush()
    }

    private fun readUntilZero(input: InputStream): ByteArray {
      val bytes = java.io.ByteArrayOutputStream()
      while (true) {
        val next = input.read()
        if (next < 0) throw EOFException()
        if (next == 0) return bytes.toByteArray()
        if (bytes.size() > MAX_PACKET) throw IOException("The message has no end")
        bytes.write(next)
      }
    }

    private const val MAX_PACKET = 16 * 1024 * 1024
  }
}
