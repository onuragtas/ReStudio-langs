package dev.restudio.data

import com.intellij.codeInsight.inline.completion.testInlineCompletion
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.sun.net.httpserver.HttpServer
import dev.restudio.data.ai.AiCompletionClient
import dev.restudio.data.ai.AiProvider
import dev.restudio.data.ai.AiSettings
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

class AiInlineCompletionTest : BasePlatformTestCase() {
  private lateinit var server: HttpServer
  private val requests = CopyOnWriteArrayList<String>()

  // The test DSL waits on the EDT, so the test must not run on it.
  override fun runInDispatchThread(): Boolean = false

  override fun setUp() {
    super.setUp()
    server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/infill") { exchange ->
      requests.add(exchange.requestBody.readAllBytes().decodeToString())
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { it.write("""{"content":"price * count<|endoftext|>"}""".toByteArray()) }
    }
    server.start()
    AiSettings.provider = AiProvider.OPENAI_COMPATIBLE
    AiSettings.baseUrl = "http://127.0.0.1:${server.address.port}/v1"
    AiSettings.completionEnabled = true
  }

  override fun tearDown() {
    try {
      server.stop(0)
      AiSettings.completionEnabled = false
      AiSettings.baseUrl = ""
      AiSettings.provider = AiProvider.OFF
      AiCompletionClient.reset()
    }
    catch (e: Throwable) {
      addSuppressedException(e)
    }
    finally {
      super.tearDown()
    }
  }

  fun `test the editor shows and inserts the completion of the model`() = myFixture.testInlineCompletion(30.seconds) {
    init(PlainTextFileType.INSTANCE, "price = 3\ncount = 4\ntotal = <caret>\n")
    callInlineCompletion()
    delay()
    assertInlineRender("price * count")
    insert()
    assertFileContent("price = 3\ncount = 4\ntotal = price * count<caret>\n")
    assertTrue(requests.single(), "\"input_prefix\":\"price = 3\\ncount = 4\\ntotal = \"" in requests.single())
  }

  fun `test the completion is off by default`() = myFixture.testInlineCompletion(30.seconds) {
    AiSettings.completionEnabled = false
    init(PlainTextFileType.INSTANCE, "total = <caret>\n")
    callInlineCompletion()
    delay()
    assertInlineHidden()
    assertTrue(requests.isEmpty())
  }

  fun `test a caret inside a word gets no completion`() = myFixture.testInlineCompletion(30.seconds) {
    init(PlainTextFileType.INSTANCE, "total = pri<caret>ce\n")
    callInlineCompletion()
    delay()
    assertInlineHidden()
    assertTrue(requests.isEmpty())
  }
}
