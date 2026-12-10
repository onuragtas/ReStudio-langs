package dev.restudio.core.lsp

import com.google.gson.JsonParser
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.services.LanguageClient
import org.eclipse.lsp4j.services.LanguageServer
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Checks the trace of [FilteringLauncherBuilder].
 *
 * Before the fix, the lsp4j tracer got the consumers of ReStudio and not the [org.eclipse.lsp4j.jsonrpc.RemoteEndpoint].
 * Thus it wrote all the messages as "Sending", and it wrote "Unmatched response message" for each response of the
 * server (also for the `initialize` response).
 */
class FilteringLauncherTraceTest : BasePlatformTestCase() {
  fun `test the trace shows the direction of each message`() {
    val clientOut = PipedOutputStream()
    val serverIn = PipedInputStream(clientOut, 1 shl 16)
    val serverOut = PipedOutputStream()
    val clientIn = PipedInputStream(serverOut, 1 shl 16)
    // The server answers each request with null and sends one request to the client.
    val server = thread(isDaemon = true) {
      runCatching {
        write(serverOut, """{"jsonrpc":"2.0","id":7,"method":"window/workDoneProgress/create","params":{"token":"t"}}""")
        while (true) {
          val message = JsonParser.parseString(read(serverIn) ?: break).asJsonObject
          if (message.has("method") && message.has("id")) write(serverOut, """{"jsonrpc":"2.0","id":${message["id"]},"result":null}""")
        }
      }
    }
    val trace = StringWriter()
    val client = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(LanguageClient::class.java)) { _, _, _ -> null }
    val launcher = FilteringLauncherBuilder<LanguageServer>(object : TracingClientFeatures() {})
      .setLocalService(client)
      .setRemoteInterface(LanguageServer::class.java)
      .setInput(clientIn)
      .setOutput(clientOut)
      .traceMessages(PrintWriter(trace, true))
      .create()
    val listening = launcher.startListening()
    try {
      val params = HoverParams(TextDocumentIdentifier("file:///project/main.go"), Position(1, 2))
      assertNull(launcher.remoteProxy.textDocumentService.hover(params).get(10, TimeUnit.SECONDS))
    }
    finally {
      listening.cancel(true)
      clientOut.close()
      serverOut.close()
      server.join(1000)
    }
    val text = trace.toString()
    assertTrue(text, text.contains("Sending request 'textDocument/hover - (1)'"))
    assertTrue(text, text.contains("Received response 'textDocument/hover - (1)'"))
    assertTrue(text, text.contains("Received request 'window/workDoneProgress/create - (7)'"))
    assertTrue(text, text.contains("Sending response 'window/workDoneProgress/create - (7)'"))
    // The tracer formats the parameters with the JSON handler of the connection.
    assertTrue(text, text.contains("\"uri\": \"file:///project/main.go\""))
  }

  private companion object {
    fun read(input: InputStream): String? {
      var length = -1
      val line = StringBuilder()
      while (true) {
        val c = input.read()
        if (c < 0) return null
        if (c == '\n'.code) {
          val header = line.toString().trim()
          line.clear()
          if (header.isEmpty()) break
          if (header.startsWith("Content-Length:", ignoreCase = true)) length = header.substringAfter(':').trim().toInt()
        }
        else line.append(c.toChar())
      }
      return String(input.readNBytes(length), Charsets.UTF_8)
    }

    fun write(output: OutputStream, body: String) {
      val bytes = body.toByteArray(Charsets.UTF_8)
      output.write("Content-Length: ${bytes.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
      output.write(bytes)
      output.flush()
    }
  }
}
