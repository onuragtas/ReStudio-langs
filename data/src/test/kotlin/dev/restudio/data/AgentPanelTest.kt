package dev.restudio.data

import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.ai.agent.AgentPanel
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.io.File
import java.nio.file.Files
import javax.swing.TransferHandler

class AgentPanelTest : BasePlatformTestCase() {
  private class FileList(private val files: List<File>) : Transferable {
    override fun getTransferDataFlavors() = arrayOf(DataFlavor.javaFileListFlavor)
    override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.javaFileListFlavor
    override fun getTransferData(flavor: DataFlavor): Any = if (isDataFlavorSupported(flavor)) files else throw java.awt.datatransfer.UnsupportedFlavorException(flavor)
  }

  fun `test retry continues the chat after a model error`() {
    val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
    val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      requests.add(exchange.requestBody.readAllBytes().decodeToString())
      if (requests.size == 1) {
        val body = """{"error":{"message":"The model is loading"}}""".toByteArray()
        exchange.sendResponseHeaders(503, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
      }
      else {
        exchange.sendResponseHeaders(200, 0)
        exchange.responseBody.use { it.write("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello again.\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n".toByteArray()) }
      }
    }
    server.start()
    val properties = com.intellij.ide.util.PropertiesComponent.getInstance()
    val keys = mapOf(
      "restudio.data.ai.provider" to "OPENAI_COMPATIBLE",
      "restudio.data.ai.baseUrl" to "http://127.0.0.1:${server.address.port}/v1",
      "restudio.data.ai.model" to "test",
    )
    keys.forEach { (key, value) -> properties.setValue(key, value) }
    val panel = AgentPanel(project)
    try {
      panel.sendForTest("Say hello.")
      waitUntil(panel) { !panel.isRunning }
      assertTrue(panel.transcriptText, panel.transcriptText.contains("The model is loading") && panel.transcriptText.contains("Retry"))

      panel.retryForTest()
      waitUntil(panel) { !panel.isRunning }
      assertTrue(panel.transcriptText, panel.transcriptText.contains("Hello again."))
      assertEquals(2, requests.size)
      // The retry sends the same conversation: one user message, no second copy.
      assertEquals(1, Regex("Say hello.").findAll(requests[1]).count())
    }
    finally {
      Disposer.dispose(panel)
      keys.keys.forEach(properties::unsetValue)
      server.stop(0)
    }
  }

  fun `test the status line shows the context, the tokens and the cost`() {
    val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      exchange.requestBody.readAllBytes()
      val body = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Done.\"},\"finish_reason\":\"stop\"}]}\n\n" +
                 "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":12400,\"completion_tokens\":600,\"prompt_tokens_details\":{\"cached_tokens\":8000},\"cost\":0.0031}}\n\n" +
                 "data: [DONE]\n\n"
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { it.write(body.toByteArray()) }
    }
    server.start()
    val properties = com.intellij.ide.util.PropertiesComponent.getInstance()
    val keys = mapOf(
      "restudio.data.ai.provider" to "OPENAI_COMPATIBLE",
      "restudio.data.ai.baseUrl" to "http://127.0.0.1:${server.address.port}/v1",
      "restudio.data.ai.model" to "test",
      "restudio.data.ai.agent.contextTokens" to "100000",
    )
    keys.forEach { (key, value) -> properties.setValue(key, value) }
    val panel = AgentPanel(project)
    try {
      // Without prices in the settings, the panel shows the cost of the service.
      panel.sendForTest("Do it.")
      waitUntil(panel) { !panel.isRunning }
      // The side panel shows the tokens, so the status line has the context and the cost.
      assertEquals("Context 13.0k / 100.0k (13%) · $0.0031", panel.statusText)
      assertTrue(panel.transcriptText, panel.transcriptText.contains("This task: 1 model calls · in 12.4k · out 600 (cached 8.0k) · $0.0031"))
      assertTrue(panel.statusTooltip.orEmpty(), panel.statusTooltip.orEmpty().contains("Cost of the service: $0.0031"))

      // With prices, the panel computes the cost of the new call: 4400 input, 8000 cache read and 600 output tokens give $0.0076.
      properties.setValue("restudio.data.ai.price.input", "1")
      properties.setValue("restudio.data.ai.price.cachedInput", "0.1")
      properties.setValue("restudio.data.ai.price.output", "4")
      panel.sendForTest("Again.")
      waitUntil(panel) { !panel.isRunning }
      assertTrue(panel.statusText, panel.statusText.endsWith("(13%) · $0.0107"))

      // The side panel shows the session, its context, its cost and the cost of today from the ledger.
      waitUntil(panel) { panel.sidebarTexts.any { "This chat: <b>$0.0107</b>" in it } }
      val texts = panel.sidebarTexts
      // The panel opens the last saved chat of the project, so the title can come from another test.
      assertTrue(texts.toString(), texts[0].isNotEmpty() && texts[0] in texts.drop(4))
      assertEquals("test", texts[1])
      assertEquals("Context 13.0k / 100.0k (13%)", texts[2])
      assertTrue(texts[3], "in 24.8k · out 1.2k · cached 16.0k · 2 calls" in texts[3] && "Today: <b>$" in texts[3])
    }
    finally {
      Disposer.dispose(panel)
      (keys.keys + listOf("restudio.data.ai.price.input", "restudio.data.ai.price.cachedInput", "restudio.data.ai.price.output")).forEach(properties::unsetValue)
      server.stop(0)
    }
  }

  fun `test a long tool output opens on click`() {
    val panel = AgentPanel(project)
    try {
      val text = (1..20).joinToString("\n") { "line $it" }
      panel.appendToolResultForTest(false, text)
      // Only the first lines show, with a link for the rest.
      assertTrue(panel.transcriptText, "line 1" in panel.transcriptText)
      assertFalse(panel.transcriptText, "line 20" in panel.transcriptText)
      assertTrue(panel.transcriptText, "show 16 more lines" in panel.transcriptText)
      // The click opens the full output and removes the link.
      assertTrue(panel.expandFirstForTest())
      assertTrue(panel.transcriptText, "line 20" in panel.transcriptText)
      assertFalse(panel.transcriptText, "more lines" in panel.transcriptText)
      // A short output comes in full, with no link.
      panel.appendToolResultForTest(false, "only one line")
      assertFalse(panel.expandFirstForTest())
    }
    finally {
      Disposer.dispose(panel)
    }
  }

  fun `test a message typed while a task runs waits for the task`() {
    val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
    val release = java.util.concurrent.CountDownLatch(1)
    val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      requests.add(exchange.requestBody.readAllBytes().decodeToString())
      // Hold the first task open until the test queues the second message.
      if (requests.size == 1) release.await(10, java.util.concurrent.TimeUnit.SECONDS)
      val text = if (requests.size == 1) "First done." else "Second done."
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { it.write("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"$text\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n".toByteArray()) }
    }
    server.start()
    val properties = com.intellij.ide.util.PropertiesComponent.getInstance()
    val keys = mapOf(
      "restudio.data.ai.provider" to "OPENAI_COMPATIBLE",
      "restudio.data.ai.baseUrl" to "http://127.0.0.1:${server.address.port}/v1",
      "restudio.data.ai.model" to "test",
    )
    keys.forEach { (key, value) -> properties.setValue(key, value) }
    val panel = AgentPanel(project)
    try {
      panel.sendForTest("first")
      // Wait until the first task is in the model call, so it is truly running.
      waitUntil(panel) { requests.size == 1 && panel.isRunning }
      // The second message waits; it does not start a second request yet.
      panel.sendForTest("second")
      assertEquals(1, panel.queuedCount)
      assertTrue(panel.transcriptText, panel.transcriptText.contains("queued: second"))
      assertEquals(1, requests.size)
      release.countDown()
      waitUntil(panel) { !panel.isRunning && panel.queuedCount == 0 }
      // The queued message ran after the first task, in the same chat.
      assertEquals(2, requests.size)
      assertTrue(panel.transcriptText, panel.transcriptText.contains("First done.") && panel.transcriptText.contains("Second done."))
    }
    finally {
      release.countDown()
      Disposer.dispose(panel)
      keys.keys.forEach(properties::unsetValue)
      server.stop(0)
    }
  }

  fun `test a code block of the answer can go into the editor`() {
    val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      exchange.requestBody.readAllBytes()
      val events = listOf(
        """{"choices":[{"index":0,"delta":{"content":"Use this:\n```kotlin\nval answer = 42\n"}}]}""",
        """{"choices":[{"index":0,"delta":{"content":"```\nDone."},"finish_reason":"stop"}]}""",
      )
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { out -> out.write((events.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n").toByteArray()) }
    }
    server.start()
    val properties = com.intellij.ide.util.PropertiesComponent.getInstance()
    val keys = mapOf(
      "restudio.data.ai.provider" to "OPENAI_COMPATIBLE",
      "restudio.data.ai.baseUrl" to "http://127.0.0.1:${server.address.port}/v1",
      "restudio.data.ai.model" to "test",
    )
    keys.forEach { (key, value) -> properties.setValue(key, value) }
    val panel = AgentPanel(project)
    try {
      myFixture.configureByText("Main.kt", "fun main() {\n  <caret>\n}\n")
      panel.sendForTest("Give the answer.")
      waitUntil(panel) { !panel.isRunning }
      assertTrue(panel.transcriptText, panel.transcriptText.contains("Use this:\nval answer = 42\nCopy   Insert at Caret\n\nDone."))

      panel.clickActionForTest("Insert at Caret")
      assertEquals("fun main() {\n  val answer = 42\n}\n", myFixture.editor.document.text)

      panel.clickActionForTest("Copy")
      assertEquals("val answer = 42", CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor))
    }
    finally {
      Disposer.dispose(panel)
      keys.keys.forEach(properties::unsetValue)
      server.stop(0)
    }
  }

  private fun waitUntil(panel: AgentPanel, condition: () -> Boolean) {
    val end = System.currentTimeMillis() + 30_000
    while (!condition()) {
      if (System.currentTimeMillis() > end) fail("timeout: " + panel.transcriptText)
      com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
      Thread.sleep(50)
    }
    com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
  }

  private class ImageOnly(private val image: java.awt.Image) : Transferable {
    override fun getTransferDataFlavors() = arrayOf(DataFlavor.imageFlavor)
    override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.imageFlavor
    override fun getTransferData(flavor: DataFlavor): Any = if (isDataFlavorSupported(flavor)) image else throw java.awt.datatransfer.UnsupportedFlavorException(flavor)
  }

  fun `test a copied screenshot becomes an image attachment`() {
    val panel = AgentPanel(project)
    try {
      val image = java.awt.image.BufferedImage(4, 3, java.awt.image.BufferedImage.TYPE_INT_RGB)
      CopyPasteManager.getInstance().setContents(ImageOnly(image))
      assertTrue(panel.pasteFiles())
      val file = panel.pendingFiles.single()
      assertTrue(file.toString(), file.fileName.toString().startsWith("pasted-") && file.toString().endsWith(".png"))
      assertEquals(4, javax.imageio.ImageIO.read(file.toFile()).width)
      assertEquals("image/png", dev.restudio.data.ai.agent.AgentAttachments.images(listOf(file)).single().mediaType)
      Files.deleteIfExists(file)
    }
    finally {
      Disposer.dispose(panel)
    }
  }

  fun `test copied files become attachments`() {
    val folder = Files.createTempDirectory("agent-paste")
    val panel = AgentPanel(project)
    try {
      val capture = Files.write(folder.resolve("trace.pcap"), byteArrayOf(1, 2, 3))
      val notes = Files.writeString(folder.resolve("notes.txt"), "text")

      // Cmd+V through the IDE paste action.
      CopyPasteManager.getInstance().setContents(FileList(listOf(capture.toFile())))
      assertTrue(panel.pasteFiles())
      assertEquals(listOf(capture), panel.pendingFiles)

      // A paste or a drop through Swing.
      val handler = panel.inputComponent.transferHandler
      assertTrue(handler.importData(TransferHandler.TransferSupport(panel.inputComponent, FileList(listOf(notes.toFile(), capture.toFile())))))
      assertEquals(listOf(capture, notes), panel.pendingFiles)

      // Text is not a file.
      CopyPasteManager.getInstance().setContents(StringSelection("only text"))
      assertFalse(panel.pasteFiles())
      assertEquals(2, panel.pendingFiles.size)
    }
    finally {
      Disposer.dispose(panel)
      folder.toFile().deleteRecursively()
    }
  }
}
