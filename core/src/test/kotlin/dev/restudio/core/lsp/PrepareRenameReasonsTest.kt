package dev.restudio.core.lsp

import com.google.gson.JsonParser
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.core.CoreBundle
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.PrepareRenameParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.Message
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.jsonrpc.messages.ResponseMessage
import org.eclipse.lsp4j.services.LanguageClient
import org.eclipse.lsp4j.services.LanguageServer
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Replays the responses that `tools/lsp-probe` recorded for `textDocument/prepareRename` and `textDocument/rename` at a
 * position that the server cannot rename. Then it checks the text that LSP4IJ shows to the user.
 *
 * LSP4IJ 0.21.0 (`LSPRenameHandler.invoke`) shows the message of the cause of the failed prepareRename future in an
 * editor hint. When the result is empty, it shows "The element can't be renamed.". Thus the message of the
 * [ResponseErrorException] is the text that the user sees.
 */
class PrepareRenameReasonsTest : BasePlatformTestCase() {
  private val name = "The language server"

  // gopls v0.24 at a string literal: prepareRename gives null, rename gives the reason.
  fun `test gopls gives the reason of rename`() {
    val text = rejection(
      prepare = """"result":null""",
      rename = """"error":{"code":0,"message":"no identifier found"}""",
    )
    assertEquals("$name cannot rename this element: no identifier found", text)
  }

  // Phpactor 2026.10.07 at the keyword `function`: prepareRename gives null, rename gives no edits.
  fun `test phpactor gives no reason`() {
    val text = rejection(prepare = """"result":null""", rename = """"result":{"changes":{}}""")
    assertEquals(noReason(), text)
  }

  // Roslyn LS after solution/open at the keyword `public`: prepareRename and rename give null.
  fun `test roslyn gives no reason`() {
    val text = rejection(prepare = """"result":null""", rename = """"result":null""")
    assertEquals(noReason(), text)
  }

  // vtsls at `getElementById` of the standard library: both requests fail without details.
  fun `test vtsls error without details gives no reason`() {
    val text = rejection(
      prepare = """"error":{"code":-32603,"message":"Request textDocument/prepareRename failed unexpectedly without providing any details."}""",
      rename = """"error":{"code":-32603,"message":"Request textDocument/rename failed unexpectedly without providing any details."}""",
    )
    assertEquals(noReason(), text)
  }

  fun `test an error with a message goes to the user without a rename request`() {
    val server = RecordedServer(mapOf(PREPARE to """"error":{"code":-32803,"message":"You cannot rename this element."}"""))
    val text = server.use { it.prepareRenameError() }
    assertEquals("$name cannot rename this element: You cannot rename this element.", text)
    assertEquals(listOf(PREPARE), server.methods())
  }

  fun `test a range goes to LSP4IJ as it is`() {
    RecordedServer(mapOf(PREPARE to """"result":{"start":{"line":6,"character":9},"end":{"line":6,"character":12}}""")).use { server ->
      val result = server.client.textDocumentService.prepareRename(params()).get(10, TimeUnit.SECONDS)
      assertEquals(6, result.first.start.line)
      assertEquals(listOf(PREPARE), server.methods())
    }
  }

  fun `test content modified stays as it is`() {
    val server = RecordedServer(mapOf(PREPARE to """"error":{"code":-32801,"message":"content modified"}"""))
    val error = server.use { it.prepareRenameException() }
    assertEquals(ResponseErrorCode.ContentModified.value, error.responseError.code)
    assertEquals("content modified", error.responseError.message)
  }

  fun `test no answer to rename gives the text without a reason after the timeout`() {
    val tasks = Collections.synchronizedList(mutableListOf<Runnable>())
    val reasons = PrepareRenameReasons({ "gopls" }, { _, task -> tasks += task })
    val toServer = mutableListOf<Message>()
    val toClient = mutableListOf<Message>()
    val out = reasons.toServer { toServer += it }
    reasons.setOutput(out)
    val client = reasons.toClient { toClient += it }

    out.consume(RequestMessage().apply {
      id = "7"; method = PREPARE; params = params()
    })
    client.consume(ResponseMessage().apply { id = "7"; result = null })
    assertEquals(listOf(PREPARE, "textDocument/rename"), toServer.map { (it as RequestMessage).method })
    assertTrue(toClient.isEmpty())

    tasks.single().run()
    val response = toClient.single() as ResponseMessage
    assertEquals("7", response.id)
    assertEquals(CoreBundle.message("lsp.rename.rejected.no.reason", "gopls"), response.error.message)
  }

  private fun rejection(prepare: String, rename: String): String {
    val server = RecordedServer(mapOf(PREPARE to prepare, RENAME to rename))
    val text = server.use { it.prepareRenameError() }
    assertEquals(listOf(PREPARE, RENAME), server.methods())
    return text
  }

  private fun noReason(): String = CoreBundle.message("lsp.rename.rejected.no.reason", name)

  /**
   * A language server that answers each request with the recorded JSON members [answers] (by method). The client is
   * the launcher of ReStudio with [FilteringLauncherBuilder].
   */
  private class RecordedServer(private val answers: Map<String, String>) : AutoCloseable {
    private val clientOut = PipedOutputStream()
    private val serverIn = PipedInputStream(clientOut, 1 shl 16)
    private val serverOut = PipedOutputStream()
    private val clientIn = PipedInputStream(serverOut, 1 shl 16)
    private val received = Collections.synchronizedList(mutableListOf<String>())
    private val reader = thread(isDaemon = true) { serve() }
    private val listening: Future<Void>
    val client: LanguageServer

    init {
      val localClient = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(LanguageClient::class.java)) { _, _, _ -> null }
      val launcher = FilteringLauncherBuilder<LanguageServer>(object : TracingClientFeatures() {})
        .setLocalService(localClient)
        .setRemoteInterface(LanguageServer::class.java)
        .setInput(clientIn)
        .setOutput(clientOut)
        .create()
      listening = launcher.startListening()
      client = launcher.remoteProxy
    }

    fun methods(): List<String> = received.toList()

    fun prepareRenameException(): ResponseErrorException {
      val e = try {
        client.textDocumentService.prepareRename(params()).get(10, TimeUnit.SECONDS)
        null
      }
      catch (e: ExecutionException) {
        e.cause
      }
      return e as? ResponseErrorException ?: throw AssertionError("prepareRename did not fail with a response error: $e")
    }

    fun prepareRenameError(): String = prepareRenameException().message!!

    private fun serve() {
      try {
        while (true) {
          val body = readMessage(serverIn) ?: return
          val message = JsonParser.parseString(body).asJsonObject
          val method = message.get("method")?.asString ?: continue
          val id = message.get("id") ?: continue
          received += method
          val answer = answers[method] ?: """"result":null"""
          write(serverOut, """{"jsonrpc":"2.0","id":$id,$answer}""")
        }
      }
      catch (_: IOException) {
      }
    }

    override fun close() {
      listening.cancel(true)
      clientOut.close()
      serverOut.close()
      reader.join(1000)
    }

    private companion object {
      fun readMessage(input: InputStream): String? {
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

  private companion object {
    const val PREPARE = "textDocument/prepareRename"
    const val RENAME = "textDocument/rename"

    fun params() = PrepareRenameParams(TextDocumentIdentifier("file:///project/main.go"), Position(16, 16))
  }
}
