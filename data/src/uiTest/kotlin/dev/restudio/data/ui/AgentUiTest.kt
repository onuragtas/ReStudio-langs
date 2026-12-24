package dev.restudio.data.ui

import com.intellij.driver.client.Remote
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.openFile
import com.intellij.driver.sdk.ui.components.common.codeEditor
import com.intellij.driver.sdk.openToolWindow
import com.intellij.driver.sdk.ui.components.elements.textComponent
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.waitForProjectOpen
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Remote("javax.swing.AbstractButton")
interface RemoteButton {
  fun doClick()
}

@Remote("javax.swing.text.JTextComponent")
interface RemoteTextComponent {
  fun getDocument(): RemoteDocument
}

@Remote("javax.swing.text.Document")
interface RemoteDocument {
  fun getLength(): Int
  fun insertString(offset: Int, text: String, attributes: Any?)
}

/**
 * The AI Agent tool window with a scripted OpenAI-compatible server: the task, the streamed tool call, the diff
 * approval and the answer. The server answers like `llama-server --jinja`.
 */
class AgentUiTest {
  @Test
  fun agentEditsWithApproval() {
    val requests = CopyOnWriteArrayList<String>()
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      val request = exchange.requestBody.readAllBytes().decodeToString()
      requests.add(request)
      val events = if ("\"role\":\"tool\"" !in request) listOf(
        """{"choices":[{"index":0,"delta":{"content":"I change the file."}}]}""",
        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"edit_file","arguments":""}}]}}]}""",
        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"path\":\"README.txt\",\"old_text\":\"data UI test project.\",\"new_text\":\"agent test project.\"}"}}]}}]}""",
        """{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
        """{"choices":[],"usage":{"prompt_tokens":5200,"completion_tokens":120,"prompt_tokens_details":{"cached_tokens":3000},"cost":0.0021}}""",
      )
      else listOf(
        """{"choices":[{"index":0,"delta":{"content":"Done: README.txt has the new text."}}]}""",
        """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
        """{"choices":[],"usage":{"prompt_tokens":5600,"completion_tokens":40,"prompt_tokens_details":{"cached_tokens":5100},"cost":0.0008}}""",
      )
      exchange.responseHeaders.add("Content-Type", "text/event-stream")
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { out -> out.write((events.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n").toByteArray()) }
    }
    server.start()
    try {
      val properties = mapOf(
        "restudio.data.ai.provider" to "OPENAI_COMPATIBLE",
        "restudio.data.ai.baseUrl" to "http://127.0.0.1:${server.address.port}/v1",
        "restudio.data.ai.model" to "test-model",
      )
      UiTestIde.run("agentEditsWithApproval", UiTestIde.newProject("agent"), properties = properties) {
        waitForProjectOpen(3.minutes)
        resizeIde(1440, 860)
        waitFor("The AI Agent tool window opens", 2.minutes, interval = 2.seconds) {
          runCatching { openToolWindow("AI Agent") }
          ui.xx("//div[@accessiblename='Agent task']").list().isNotEmpty()
        }
        ui.textComponent("//div[@accessiblename='Agent task']").text = "Change the README text."
        // A notification can cover the button, so the test presses it through Swing.
        val send = ui.x("//div[@class='JButton' and @visible_text='Send']")
        withContext(OnDispatcher.EDT) { cast(send.component, RemoteButton::class).doClick() }

        val dialog = "//div[@title='Change README.txt']"
        waitFor("The diff of the change opens", 60.seconds) { ui.xx(dialog).list().isNotEmpty() }
        Thread.sleep(1500)
        ScreenReference.paint(ui.x("$dialog//div[@class='DialogRootPane']"), UiTestIde.screenshotDir.resolve("agent-diff.png"))
        val apply = ui.x("$dialog//div[@class='JButton' and @visible_text='Apply']")
        withContext(OnDispatcher.EDT) { cast(apply.component, RemoteButton::class).doClick() }

        val transcript = ui.textComponent("//div[@accessiblename='Agent conversation']")
        waitFor("The agent answers", 60.seconds, getter = { transcript.text }) { "Done: README.txt has the new text." in it }
        check("Changed README.txt." in transcript.text) { transcript.text }
        check(requests.size == 2) { "requests: ${requests.size}" }
        check("\"tool_call_id\":\"call_1\"" in requests[1] && "Changed README.txt." in requests[1]) { requests[1] }
        waitFor("The changed files show", 10.seconds, getter = { transcript.text }) { "Changed files:" in it && "Revert These Changes" in it }
        check("README.txt" in transcript.text.substringAfter("Changed files:")) { transcript.text }
        // The side panel shows the cost of the chat and the changed file with its line counts.
        val files = ui.x("//div[@class='JBList' and @accessiblename='Modified files']")
        waitFor("The side panel shows the changed file", 20.seconds) { files.present() && files.getAllTexts().any { "README.txt" in it.text } }
        waitFor("The status line shows the cost", 20.seconds) { ui.xx("//div[@class='JBLabel']").list().any { label -> label.getAllTexts().any { "$0.0029" in it.text } } }
        Thread.sleep(1000)
        ScreenReference.paint(ui.x("//div[@class='IdeFrameImpl']//div[@class='IdeRootPane']"), UiTestIde.screenshotDir.resolve("agent-window.png"))
        files.getAllTexts().first { "README.txt" in it.text }.click()
        Thread.sleep(3000)
        ScreenReference.paint(ui.x("//div[@class='IdeFrameImpl']//div[@class='IdeRootPane']"), UiTestIde.screenshotDir.resolve("agent-file-diff.png"))

        // The chat is saved. A new chat clears the panel, and the history opens the saved chat again.
        // The toolbar enables "New Chat" a moment after the task ends, so the test clicks again until the panel is empty.
        val newChat = ui.x("//div[@class='ActionButton' and @accessiblename='New Chat']")
        waitFor("The new chat is empty", 30.seconds, interval = 1.seconds, getter = { transcript.text }) {
          if (it.isNotBlank()) newChat.click()
          it.isBlank()
        }
        ui.x("//div[@class='ActionButton' and @accessiblename='Chat History']").click()
        val list = ui.x("//div[@class='HeavyWeightWindow']//div[@class='MyList' or @class='JBList']")
        waitFor("The history shows the chat", 10.seconds) { list.present() && list.getAllTexts().any { "Change the README text." in it.text } }
        list.getAllTexts().first { "Change the README text." in it.text }.click()
        waitFor("The saved chat opens", 10.seconds, getter = { transcript.text }) { "Done: README.txt has the new text." in it }
        check("Change the README text." in transcript.text) { transcript.text }
      }
    }
    finally {
      server.stop(0)
    }
  }

  @Test
  fun agentOpensALongOutput() {
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      val request = exchange.requestBody.readAllBytes().decodeToString()
      // The command prints 20 long lines without a space, so the test sees the wrapping and the "show more" link.
      val events = if ("\"role\":\"tool\"" !in request) listOf(
        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"seq 1 20 | sed 's#.*#p/&/very/long/no/space/path/segment/that/keeps/going#'\"}"}}]},"finish_reason":"tool_calls"}]}""",
      )
      else listOf(
        """{"choices":[{"index":0,"delta":{"content":"The command printed 20 lines."},"finish_reason":"stop"}]}""",
      )
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { out -> out.write((events.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n").toByteArray()) }
    }
    server.start()
    try {
      val properties = mapOf(
        "restudio.data.ai.provider" to "OPENAI_COMPATIBLE",
        "restudio.data.ai.baseUrl" to "http://127.0.0.1:${server.address.port}/v1",
        "restudio.data.ai.agent.mode" to "FULL_AUTO",
      )
      UiTestIde.run("agentOpensALongOutput", UiTestIde.newProject("agent-long"), properties = properties) {
        waitForProjectOpen(3.minutes)
        resizeIde(1440, 860)
        waitFor("The AI Agent tool window opens", 2.minutes, interval = 2.seconds) {
          runCatching { openToolWindow("AI Agent") }
          ui.xx("//div[@accessiblename='Agent task']").list().isNotEmpty()
        }
        ui.textComponent("//div[@accessiblename='Agent task']").text = "Print the long list."
        val send = ui.x("//div[@class='JButton' and @visible_text='Send']")
        withContext(OnDispatcher.EDT) { cast(send.component, RemoteButton::class).doClick() }
        val transcript = ui.textComponent("//div[@accessiblename='Agent conversation']")
        waitFor("The long output is cut with a link", 60.seconds, getter = { transcript.text }) {
          "p/1/very/long" in it && "more lines" in it && "p/20/very/long" !in it
        }
        Thread.sleep(1000)
        ScreenReference.paint(ui.x("//div[@class='IdeFrameImpl']//div[@class='IdeRootPane']"), UiTestIde.screenshotDir.resolve("agent-collapsed.png"))

        // A click on the link opens the rest of the output.
        transcript.getAllTexts().first { "more lines" in it.text }.click()
        waitFor("The full output opens", 30.seconds, getter = { transcript.text }) { "p/20/very/long" in it && "more lines" !in it }
        Thread.sleep(1000)
        ScreenReference.paint(ui.x("//div[@class='IdeFrameImpl']//div[@class='IdeRootPane']"), UiTestIde.screenshotDir.resolve("agent-expanded.png"))
      }
    }
    finally {
      server.stop(0)
    }
  }

  @Test
  fun agentFullAutoRunsCommands() {
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      val request = exchange.requestBody.readAllBytes().decodeToString()
      val events = if ("You summarize" in request) listOf(
        """{"choices":[{"index":0,"delta":{"content":"The agent ran the echo command. It printed agent-ran-42."},"finish_reason":"stop"}]}""",
      )
      else if ("\"role\":\"tool\"" !in request) listOf(
        """{"choices":[{"index":0,"delta":{"reasoning_content":"The user wants the echo output."}}]}""",
        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"echo agent-ran-$((6*7))\"}"}}]},"finish_reason":"tool_calls"}]}""",
      )
      else listOf(
        """{"choices":[{"index":0,"delta":{"content":"The command printed:\n```text\nagent-ran-42\n"}}]}""",
        """{"choices":[{"index":0,"delta":{"content":"```\nThe command printed its output."},"finish_reason":"stop"}]}""",
      )
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { out -> out.write((events.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n").toByteArray()) }
    }
    server.start()
    try {
      val properties = mapOf(
        "restudio.data.ai.provider" to "OPENAI_COMPATIBLE",
        "restudio.data.ai.baseUrl" to "http://127.0.0.1:${server.address.port}/v1",
        "restudio.data.ai.agent.mode" to "FULL_AUTO",
      )
      UiTestIde.run("agentFullAutoRunsCommands", UiTestIde.newProject("agent-auto"), properties = properties) {
        waitForProjectOpen(3.minutes)
        resizeIde(1440, 860)
        waitFor("The AI Agent tool window opens", 2.minutes, interval = 2.seconds) {
          runCatching { openToolWindow("AI Agent") }
          ui.xx("//div[@accessiblename='Agent task']").list().isNotEmpty()
        }
        check(ui.xx("//div[@accessiblename='Attach Files']").list().isNotEmpty()) { "no attach button" }
        check(ui.xx("//div[@class='ComboBox' and @accessiblename='Mode:']").list().isNotEmpty()) { "no mode selector" }
        ui.textComponent("//div[@accessiblename='Agent task']").text = "Run the echo command."
        val send = ui.x("//div[@class='JButton' and @visible_text='Send']")
        withContext(OnDispatcher.EDT) { cast(send.component, RemoteButton::class).doClick() }
        val transcript = ui.textComponent("//div[@accessiblename='Agent conversation']")
        waitFor("The command runs without a question", 60.seconds, getter = { transcript.text }) { "The command printed its output." in it }
        check("agent-ran-42" in transcript.text) { transcript.text }
        check("Thinking\nThe user wants the echo output." in transcript.text) { transcript.text }
        check("The command printed:\nagent-ran-42\nCopy   Insert at Caret\n\nThe command printed its output." in transcript.text && "```" !in transcript.text) { transcript.text }
        Thread.sleep(1000)
        ScreenReference.paint(ui.x("//div[@class='IdeFrameImpl']//div[@class='IdeRootPane']"), UiTestIde.screenshotDir.resolve("agent-full-auto.png"))

        // "/compact" puts the chat into a summary.
        ui.textComponent("//div[@accessiblename='Agent task']").text = "/compact"
        withContext(OnDispatcher.EDT) { cast(send.component, RemoteButton::class).doClick() }
        waitFor("The chat becomes a summary", 60.seconds, getter = { transcript.text }) {
          "The earlier conversation is now a summary" in it && "It printed agent-ran-42." in it
        }

        // An "@" in the input opens the project files. The chosen file goes into the text and becomes an attachment.
        val input = ui.textComponent("//div[@accessiblename='Agent task']")
        input.text = "Read "
        withContext(OnDispatcher.EDT) {
          val document = cast(input.component, RemoteTextComponent::class).getDocument()
          document.insertString(document.getLength(), "@", null)
        }
        val list = ui.x("//div[@class='HeavyWeightWindow']//div[@class='MyList' or @class='JBList']")
        waitFor("The project files show", 30.seconds) { list.present() && list.getAllTexts().any { it.text == "README.txt" } }
        list.getAllTexts().first { it.text == "README.txt" }.click()
        waitFor("The file goes into the input", 10.seconds, getter = { input.text }) { it == "Read @README.txt " }
        waitFor("The file is attached", 10.seconds) { ui.xx("//div[@class='JBLabel' and contains(@visible_text, 'README.txt')]").list().isNotEmpty() }
      }
    }
    finally {
      server.stop(0)
    }
  }

  @Test
  fun agentUsesAnMcpServer() {
    val requests = CopyOnWriteArrayList<String>()
    val calls = CopyOnWriteArrayList<String>()
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      val request = exchange.requestBody.readAllBytes().decodeToString()
      requests.add(request)
      val events = if ("\"role\":\"tool\"" !in request) listOf(
        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"mcp_tickets_close_ticket","arguments":"{\"id\":\"T-7\"}"}}]},"finish_reason":"tool_calls"}]}""",
      )
      else listOf("""{"choices":[{"index":0,"delta":{"content":"The ticket is closed."},"finish_reason":"stop"}]}""")
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { out -> out.write((events.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n").toByteArray()) }
    }
    // The MCP server with the streamable HTTP transport.
    server.createContext("/mcp") { exchange ->
      val request = com.google.gson.JsonParser.parseString(exchange.requestBody.readAllBytes().decodeToString()).asJsonObject
      if (!request.has("id")) {
        exchange.sendResponseHeaders(202, -1)
        exchange.close()
        return@createContext
      }
      val result = when (request.get("method").asString) {
        "initialize" -> """{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"tickets","version":"1"}}"""
        "tools/list" -> """{"tools":[{"name":"close_ticket","description":"Closes a ticket.","inputSchema":{"type":"object","properties":{"id":{"type":"string"}}}}]}"""
        else -> {
          calls.add(request.getAsJsonObject("params").toString())
          """{"content":[{"type":"text","text":"Ticket T-7 is closed now."}]}"""
        }
      }
      val bytes = """{"jsonrpc":"2.0","id":${request.get("id")},"result":$result}""".toByteArray()
      exchange.responseHeaders.add("Content-Type", "application/json")
      exchange.sendResponseHeaders(200, bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    try {
      val port = server.address.port
      val properties = mapOf(
        "restudio.data.ai.provider" to "OPENAI_COMPATIBLE",
        "restudio.data.ai.baseUrl" to "http://127.0.0.1:$port/v1",
        "restudio.data.ai.agent.mode" to "ASK",
        "restudio.data.ai.agent.mcp" to """{"mcpServers": {"tickets": {"url": "http://127.0.0.1:$port/mcp"}}}""",
      )
      UiTestIde.run("agentUsesAnMcpServer", UiTestIde.newProject("agent-mcp"), properties = properties) {
        waitForProjectOpen(3.minutes)
        resizeIde(1440, 860)
        waitFor("The AI Agent tool window opens", 2.minutes, interval = 2.seconds) {
          runCatching { openToolWindow("AI Agent") }
          ui.xx("//div[@accessiblename='Agent task']").list().isNotEmpty()
        }
        ui.textComponent("//div[@accessiblename='Agent task']").text = "Close the ticket T-7."
        val send = ui.x("//div[@class='JButton' and @visible_text='Send']")
        withContext(OnDispatcher.EDT) { cast(send.component, RemoteButton::class).doClick() }
        // The tool can change things, so the agent asks first.
        val allow = ui.x("//div[@class='JButton' and @visible_text='Allow in This Chat']")
        waitFor("The agent asks for the MCP tool", 60.seconds) { allow.present() }
        check(ui.xx("//div[contains(@visible_text, 'close_ticket') and contains(@visible_text, 'tickets')]").list().isNotEmpty()) { "no tool name in the question" }
        allow.click()
        val transcript = ui.textComponent("//div[@accessiblename='Agent conversation']")
        waitFor("The agent ends the task", 60.seconds, getter = { transcript.text }) { "The ticket is closed." in it }
        check("mcp_tickets_close_ticket" in requests.first()) { "no MCP tool in the request" }
        check(calls.single() == """{"name":"close_ticket","arguments":{"id":"T-7"}}""") { calls.toString() }
        check("Ticket T-7 is closed now." in requests.last()) { requests.last() }
      }
    }
    finally {
      server.stop(0)
    }
  }

  @Test
  fun agentReadsTheProblemsOfTheIde() {
    val requests = CopyOnWriteArrayList<String>()
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      val request = exchange.requestBody.readAllBytes().decodeToString()
      requests.add(request)
      val events = if ("\"tool_call_id\":\"call_3\"" in request && "call_4" !in request) listOf(
        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_4","type":"function","function":{"name":"rename_symbol","arguments":"{\"name\":\"countOrders\",\"new_name\":\"countAll\"}"}}]},"finish_reason":"tool_calls"}]}""",
      )
      else if ("\"role\":\"tool\"" !in request) listOf(
        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"get_problems","arguments":"{\"path\":\"broken.json\"}"}},""" +
        """{"index":1,"id":"call_2","type":"function","function":{"name":"find_symbol","arguments":"{\"name\":\"countOrders\"}"}},""" +
        """{"index":2,"id":"call_3","type":"function","function":{"name":"find_usages","arguments":"{\"name\":\"countOrders\"}"}}]},"finish_reason":"tool_calls"}]}""",
      )
      else listOf("""{"choices":[{"index":0,"delta":{"content":"The file has an error."},"finish_reason":"stop"}]}""")
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { out -> out.write((events.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n").toByteArray()) }
    }
    server.start()
    try {
      val project = UiTestIde.newProject("agent-problems")
      project.resolve("broken.json").toFile().writeText("{\n  \"name\": \"x\",\n  \"size\": \n}\n")
      project.resolve("src/shop").toFile().mkdirs()
      project.resolve("src/shop/OrderService.java").toFile().writeText("package shop;\n\npublic class OrderService {\n  public int countOrders() {\n    return 0;\n  }\n}\n")
      project.resolve("src/shop/Report.java").toFile().writeText("package shop;\n\nclass Report {\n  int total(OrderService service) {\n    return service.countOrders();\n  }\n}\n")
      val properties = mapOf(
        "restudio.data.ai.provider" to "OPENAI_COMPATIBLE",
        "restudio.data.ai.baseUrl" to "http://127.0.0.1:${server.address.port}/v1",
        "restudio.data.ai.agent.mode" to "AUTO_EDIT",
      )
      UiTestIde.run("agentReadsTheProblemsOfTheIde", project, properties = properties) {
        waitForProjectOpen(3.minutes)
        waitFor("The AI Agent tool window opens", 2.minutes, interval = 2.seconds) {
          runCatching { openToolWindow("AI Agent") }
          ui.xx("//div[@accessiblename='Agent task']").list().isNotEmpty()
        }
        ui.textComponent("//div[@accessiblename='Agent task']").text = "Check broken.json."
        val send = ui.x("//div[@class='JButton' and @visible_text='Send']")
        withContext(OnDispatcher.EDT) { cast(send.component, RemoteButton::class).doClick() }
        val transcript = ui.textComponent("//div[@accessiblename='Agent conversation']")
        waitFor("The agent answers", 2.minutes, getter = { transcript.text }) { "The file has an error." in it }
        val result = requests.first { "\"tool_call_id\":\"call_3\"" in it }
        check(Regex("line 3: ERROR: [^\"]+").containsMatchIn(result) || Regex("line 4: ERROR: [^\"]+").containsMatchIn(result)) { result }
        check("src/shop/OrderService.java:4: symbol countOrders" in result) { result }
        check("src/shop/Report.java:5: return service.countOrders();" in result) { result }
        // The rename of the IDE changes the declaration and the usage in the other file.
        val renamed = requests.last()
        check("Renamed countOrders to countAll in 2 files" in renamed) { renamed }
        waitFor("The files have the new name", 30.seconds) {
          "service.countAll()" in project.resolve("src/shop/Report.java").toFile().readText() &&
          "public int countAll()" in project.resolve("src/shop/OrderService.java").toFile().readText()
        }
      }
    }
    finally {
      server.stop(0)
    }
  }

  @Test
  fun agentFixesAnErrorFromTheEditor() {
    val requests = CopyOnWriteArrayList<String>()
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      requests.add(exchange.requestBody.readAllBytes().decodeToString())
      val body = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"I fixed it.\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { it.write(body.toByteArray()) }
    }
    server.start()
    try {
      val project = UiTestIde.newProject("agent-fix")
      project.resolve("broken.json").toFile().writeText("{\n  \"name\": \"x\",\n  \"size\": ]\n}\n")
      val properties = mapOf(
        "restudio.data.ai.provider" to "OPENAI_COMPATIBLE",
        "restudio.data.ai.baseUrl" to "http://127.0.0.1:${server.address.port}/v1",
      )
      UiTestIde.run("agentFixesAnErrorFromTheEditor", project, properties = properties) {
        waitForProjectOpen(3.minutes)
        openFile("broken.json")
        val editor = ui.codeEditor("//div[@class='EditorsSplitters']//div[@class='EditorComponentImpl']")
        waitFor("The editor shows the file", 60.seconds, interval = 1.seconds) { "\"size\": ]" in editor.text }
        editor.goToPosition(3, 11)
        // The highlighting needs some time after the file opens.
        var seen = ""
        var clicked = false
        // The wait can call the check again after the click, so the check clicks only once.
        waitFor("Alt+Enter shows the fix with the agent", 60.seconds, interval = 2.seconds, getter = { seen }) {
          if (clicked) return@waitFor true
          invokeAction("ShowIntentionActions", now = false, component = editor.component)
          Thread.sleep(1000)
          val texts = ui.xx("//div[@class='HeavyWeightWindow']").list().flatMap { window -> window.getAllTexts() }
          seen = texts.joinToString(" | ") { it.text }
          val item = texts.firstOrNull { "Fix with AI Agent" in it.text }
          // The IDE can have no focus owner for a moment. The next try of the wait presses the key again.
          if (item == null) runCatching { ui.keyboard { escape() } }
          else {
            item.click()
            clicked = true
          }
          clicked
        }
        val transcript = ui.textComponent("//div[@accessiblename='Agent conversation']")
        waitFor("The agent answers", 60.seconds, getter = { transcript.text }) { "I fixed it." in it }
        check(requests.size == 1 && "Fix the error in broken.json at line 3" in requests[0]) { requests.joinToString() }
        // The selected code goes with the task. The request is JSON, so the quotes have a backslash.
        check("\\\"size\\\": ]" in requests[0]) { requests[0] }
      }
    }
    finally {
      server.stop(0)
    }
  }

  @Test
  fun aiReadsAndDescribesTheUncommittedChanges() {
    val requests = CopyOnWriteArrayList<String>()
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      val request = exchange.requestBody.readAllBytes().decodeToString()
      requests.add(request)
      val events = if ("You write the commit message" in request) listOf(
        """{"choices":[{"index":0,"delta":{"content":"<think>The README has a new text.</think>"}}]}""",
        """{"choices":[{"index":0,"delta":{"content":"Change the README text\n\nThe agent test needs "}}]}""",
        """{"choices":[{"index":0,"delta":{"content":"the new text."},"finish_reason":"stop"}]}""",
      )
      else if ("\"role\":\"tool\"" !in request) listOf(
        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"get_changes","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}""",
      )
      else listOf("""{"choices":[{"index":0,"delta":{"content":"README.txt has a new text."},"finish_reason":"stop"}]}""")
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { out -> out.write((events.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n").toByteArray()) }
    }
    server.start()
    try {
      val project = UiTestIde.newProject("agent-changes")
      fun git(vararg args: String) {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=Test", "-c", "user.email=test@example.com", "-c", "commit.gpgsign=false") + args)
          .directory(project.toFile()).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${args.joinToString(" ")}: $output" }
      }
      git("init", "-q")
      git("add", "README.txt")
      git("commit", "-q", "-m", "docs: add the README")
      project.resolve("README.txt").toFile().writeText("ReStudio agent UI test project.\n")
      val properties = mapOf(
        "restudio.data.ai.provider" to "OPENAI_COMPATIBLE",
        "restudio.data.ai.baseUrl" to "http://127.0.0.1:${server.address.port}/v1",
        "restudio.data.ai.model" to "test-model",
      )
      UiTestIde.run("aiReadsAndDescribesTheUncommittedChanges", project, properties = properties) {
        waitForProjectOpen(3.minutes)
        resizeIde(1440, 860)
        waitFor("The AI Agent tool window opens", 2.minutes, interval = 2.seconds) {
          runCatching { openToolWindow("AI Agent") }
          ui.xx("//div[@accessiblename='Agent task']").list().isNotEmpty()
        }
        ui.textComponent("//div[@accessiblename='Agent task']").text = "What did I change?"
        val send = ui.x("//div[@class='JButton' and @visible_text='Send']")
        withContext(OnDispatcher.EDT) { cast(send.component, RemoteButton::class).doClick() }
        val transcript = ui.textComponent("//div[@accessiblename='Agent conversation']")
        waitFor("The agent answers", 2.minutes, getter = { transcript.text }) { "README.txt has a new text." in it }
        val result = requests.first { "\"tool_call_id\":\"call_1\"" in it }
        check("Index: README.txt" in result && "-ReStudio data UI test project." in result && "+ReStudio agent UI test project." in result) { result }

        waitFor("The Commit tool window opens", 1.minutes, interval = 2.seconds) {
          runCatching { openToolWindow("Commit") }
          ui.xx("//div[@class='ActionButton' and @accessiblename='Generate Commit Message with AI']").list().isNotEmpty()
        }
        val message = ui.textComponent("//div[@class='CommitMessage']//div[@class='EditorComponentImpl']")
        message.text = "readme text"
        ui.x("//div[@class='ActionButton' and @accessiblename='Generate Commit Message with AI']").click()
        waitFor("The AI writes the commit message", 1.minutes, getter = { message.text }) {
          it == "Change the README text\n\nThe agent test needs the new text."
        }
        val prompt = requests.first { "You write the commit message" in it }
        check("docs: add the README" in prompt && "readme text" in prompt && "+ReStudio agent UI test project." in prompt) { prompt }
        Thread.sleep(1000)
        ScreenReference.paint(ui.x("//div[@class='IdeFrameImpl']//div[@class='IdeRootPane']"), UiTestIde.screenshotDir.resolve("ai-commit-message.png"))
      }
    }
    finally {
      server.stop(0)
    }
  }

  @Test
  fun agentRunsARunConfiguration() {
    val requests = CopyOnWriteArrayList<String>()
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      val request = exchange.requestBody.readAllBytes().decodeToString()
      requests.add(request)
      val events = when {
        "\"tool_call_id\":\"call_2\"" in request -> listOf("""{"choices":[{"index":0,"delta":{"content":"The greeting run failed with exit code 3."},"finish_reason":"stop"}]}""")
        "\"tool_call_id\":\"call_1\"" in request -> listOf(
          """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_2","type":"function","function":{"name":"run_configuration","arguments":"{\"name\":\"Greeting\"}"}}]},"finish_reason":"tool_calls"}]}""",
        )
        else -> listOf(
          """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"list_run_configurations","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}""",
        )
      }
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { out -> out.write((events.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n").toByteArray()) }
    }
    server.start()
    try {
      val project = UiTestIde.newProject("agent-run")
      // A shared run configuration of the Shell Script plugin. It runs the script text without the terminal.
      val runFolder = project.resolve(".run")
      Files.createDirectories(runFolder)
      Files.writeString(runFolder.resolve("Greeting.run.xml"), """
        <component name="ProjectRunConfigurationManager">
          <configuration default="false" name="Greeting" type="ShConfigurationType">
            <option name="SCRIPT_TEXT" value="echo hello from the run; exit 3" />
            <option name="INDEPENDENT_SCRIPT_PATH" value="true" />
            <option name="SCRIPT_PATH" value="" />
            <option name="SCRIPT_OPTIONS" value="" />
            <option name="INDEPENDENT_SCRIPT_WORKING_DIRECTORY" value="true" />
            <option name="SCRIPT_WORKING_DIRECTORY" value="${'$'}PROJECT_DIR${'$'}" />
            <option name="INDEPENDENT_INTERPRETER_PATH" value="true" />
            <option name="INTERPRETER_PATH" value="" />
            <option name="INTERPRETER_OPTIONS" value="" />
            <option name="EXECUTE_IN_TERMINAL" value="false" />
            <option name="EXECUTE_SCRIPT_FILE" value="false" />
            <envs />
            <method v="2" />
          </configuration>
        </component>
      """.trimIndent())
      val properties = mapOf(
        "restudio.data.ai.provider" to "OPENAI_COMPATIBLE",
        "restudio.data.ai.baseUrl" to "http://127.0.0.1:${server.address.port}/v1",
        "restudio.data.ai.model" to "test-model",
      )
      UiTestIde.run("agentRunsARunConfiguration", project, properties = properties) {
        waitForProjectOpen(3.minutes)
        resizeIde(1440, 860)
        waitFor("The AI Agent tool window opens", 2.minutes, interval = 2.seconds) {
          runCatching { openToolWindow("AI Agent") }
          ui.xx("//div[@accessiblename='Agent task']").list().isNotEmpty()
        }
        ui.textComponent("//div[@accessiblename='Agent task']").text = "Run the greeting."
        val send = ui.x("//div[@class='JButton' and @visible_text='Send']")
        withContext(OnDispatcher.EDT) { cast(send.component, RemoteButton::class).doClick() }

        val dialog = "//div[@title='AI Agent Wants to Run a Run Configuration']"
        waitFor("The agent asks to run the configuration", 2.minutes) { ui.xx(dialog).list().isNotEmpty() }
        Thread.sleep(1000)
        ScreenReference.paint(ui.x("$dialog//div[@class='DialogRootPane']"), UiTestIde.screenshotDir.resolve("agent-run-approval.png"))
        val run = ui.x("$dialog//div[@class='JButton' and @visible_text='Run']")
        withContext(OnDispatcher.EDT) { cast(run.component, RemoteButton::class).doClick() }

        val transcript = ui.textComponent("//div[@accessiblename='Agent conversation']")
        waitFor("The agent answers", 2.minutes, getter = { transcript.text }) { "The greeting run failed with exit code 3." in it }
        val list = requests.first { "\"tool_call_id\":\"call_1\"" in it }
        check("Greeting (Shell Script)" in list) { list }
        val result = requests.first { "\"tool_call_id\":\"call_2\"" in it }
        check("The run configuration Greeting stopped. Exit code 3." in result && "hello from the run" in result) { result }
        Thread.sleep(1000)
        ScreenReference.paint(ui.x("//div[@class='IdeFrameImpl']//div[@class='IdeRootPane']"), UiTestIde.screenshotDir.resolve("agent-run-configuration.png"))
      }
    }
    finally {
      server.stop(0)
    }
  }

  @Test
  fun aiEditsTheSelectedCodeAndExplainsIt() {
    val requests = CopyOnWriteArrayList<String>()
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      val request = exchange.requestBody.readAllBytes().decodeToString()
      requests.add(request)
      val content = if ("You change code in the editor" in request) "```json\\n  \\\"size\\\": 3\\n```" else "It is a JSON file with a name and a size."
      val body = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"$content\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
      exchange.responseHeaders.add("Content-Type", "text/event-stream")
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { it.write(body.toByteArray()) }
    }
    server.start()
    try {
      val project = UiTestIde.newProject("ai-edit")
      project.resolve("data.json").toFile().writeText("{\n  \"name\": \"x\",\n  \"size\": 1\n}\n")
      val properties = mapOf(
        "restudio.data.ai.provider" to "OPENAI_COMPATIBLE",
        "restudio.data.ai.baseUrl" to "http://127.0.0.1:${server.address.port}/v1",
        "restudio.data.ai.model" to "test-model",
      )
      UiTestIde.run("aiEditsTheSelectedCodeAndExplainsIt", project, properties = properties) {
        waitForProjectOpen(3.minutes)
        resizeIde(1440, 860)
        openFile("data.json")
        val editor = ui.codeEditor("//div[@class='EditorsSplitters']//div[@class='EditorComponentImpl']")
        waitFor("The editor shows the file", 60.seconds, interval = 1.seconds) { "\"size\": 1" in editor.text }
        editor.goToPosition(3, 1)
        invokeAction("EditorSelectLine", component = editor.component)
        invokeAction("ReStudio.Ai.EditCode", now = false, component = editor.component)

        val ask = "//div[@title='Edit Code with AI' and .//div[@class='JTextArea' or @class='JBTextArea']]"
        waitFor("The AI asks what to change", 30.seconds) { ui.xx(ask).list().isNotEmpty() }
        ui.textComponent("$ask//div[@class='JTextArea' or @class='JBTextArea']").text = "Set the size to 3."
        val ok = ui.x("$ask//div[@class='JButton' and @visible_text='OK']")
        withContext(OnDispatcher.EDT) { cast(ok.component, RemoteButton::class).doClick() }

        val diff = "//div[@title='Edit Code with AI' and .//div[@class='JButton' and @visible_text='Apply']]"
        waitFor("The diff of the change opens", 60.seconds) { ui.xx(diff).list().isNotEmpty() }
        Thread.sleep(1500)
        ScreenReference.paint(ui.x("$diff//div[@class='DialogRootPane']"), UiTestIde.screenshotDir.resolve("ai-edit-diff.png"))
        val apply = ui.x("$diff//div[@class='JButton' and @visible_text='Apply']")
        withContext(OnDispatcher.EDT) { cast(apply.component, RemoteButton::class).doClick() }
        waitFor("The change is in the file", 30.seconds, getter = { editor.text }) { "\"size\": 3" in it && "\"size\": 1" !in it }
        check(editor.text == "{\n  \"name\": \"x\",\n  \"size\": 3\n}\n") { editor.text }
        val edit = requests.single()
        check("Set the size to 3." in edit && "The marked part:" in edit && "\\\"size\\\": 1" in edit) { edit }

        editor.goToPosition(1, 1)
        invokeAction("ReStudio.Agent.Explain", now = false, component = editor.component)
        val transcript = ui.textComponent("//div[@accessiblename='Agent conversation']")
        waitFor("The agent explains the file", 60.seconds, getter = { transcript.text }) { "It is a JSON file with a name and a size." in it }
        check(requests.size == 2 && "Explain the file data.json" in requests[1]) { requests.joinToString("\n----\n") }
        Thread.sleep(1000)
        ScreenReference.paint(ui.x("//div[@class='IdeFrameImpl']//div[@class='IdeRootPane']"), UiTestIde.screenshotDir.resolve("ai-explain.png"))
      }
    }
    finally {
      server.stop(0)
    }
  }

  @Test
  fun consoleOutputGoesToTheAgent() {
    val requests = CopyOnWriteArrayList<String>()
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      requests.add(exchange.requestBody.readAllBytes().decodeToString())
      val body = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"The script stopped with exit code 3.\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { it.write(body.toByteArray()) }
    }
    server.start()
    try {
      val project = UiTestIde.newProject("agent-console")
      Files.createDirectories(project.resolve(".run"))
      Files.writeString(project.resolve(".run/Greeting.run.xml"), """
        <component name="ProjectRunConfigurationManager">
          <configuration default="false" name="Greeting" type="ShConfigurationType">
            <option name="SCRIPT_TEXT" value="echo hello from the console; exit 3" />
            <option name="INDEPENDENT_SCRIPT_PATH" value="true" />
            <option name="SCRIPT_PATH" value="" />
            <option name="SCRIPT_OPTIONS" value="" />
            <option name="INDEPENDENT_SCRIPT_WORKING_DIRECTORY" value="true" />
            <option name="SCRIPT_WORKING_DIRECTORY" value="${'$'}PROJECT_DIR${'$'}" />
            <option name="INDEPENDENT_INTERPRETER_PATH" value="true" />
            <option name="INTERPRETER_PATH" value="" />
            <option name="INTERPRETER_OPTIONS" value="" />
            <option name="EXECUTE_IN_TERMINAL" value="false" />
            <option name="EXECUTE_SCRIPT_FILE" value="false" />
            <envs />
            <method v="2" />
          </configuration>
        </component>
      """.trimIndent())
      // The workspace selects the configuration, so the Run action starts it.
      Files.createDirectories(project.resolve(".idea"))
      Files.writeString(project.resolve(".idea/workspace.xml"),
                        "<project version=\"4\">\n  <component name=\"RunManager\" selected=\"Shell Script.Greeting\" />\n</project>\n")
      val properties = mapOf(
        "restudio.data.ai.provider" to "OPENAI_COMPATIBLE",
        "restudio.data.ai.baseUrl" to "http://127.0.0.1:${server.address.port}/v1",
        "restudio.data.ai.model" to "test-model",
      )
      UiTestIde.run("consoleOutputGoesToTheAgent", project, properties = properties) {
        waitForProjectOpen(3.minutes)
        resizeIde(1440, 860)
        // A shell script run shows its output in a console of the terminal, not in an editor.
        val terminal = "//div[@class='JBTerminalPanel']"
        waitFor("The run starts", 2.minutes, interval = 5.seconds) {
          val shown = ui.xx(terminal).list().isNotEmpty()
          if (!shown) runCatching { invokeAction("Run", now = false) }
          shown
        }
        Thread.sleep(3000)
        // The action is in the "More" menu of the run tab. The test calls it with the console as the context.
        invokeAction("ReStudio.Agent.Send", component = ui.x(terminal).component)
        waitFor("The AI Agent tool window opens", 60.seconds, interval = 1.seconds) { ui.xx("//div[@accessiblename='Agent task']").list().isNotEmpty() }
        waitFor("The console text is attached", 30.seconds) { ui.xx("//div[@class='JBLabel' and @visible_text='Console: Greeting']").list().isNotEmpty() }
        Thread.sleep(1000)
        ScreenReference.paint(ui.x("//div[@class='IdeFrameImpl']//div[@class='IdeRootPane']"), UiTestIde.screenshotDir.resolve("agent-console.png"))
        ui.textComponent("//div[@accessiblename='Agent task']").text = "Why did the run fail?"
        val send = ui.x("//div[@class='JButton' and @visible_text='Send']")
        withContext(OnDispatcher.EDT) { cast(send.component, RemoteButton::class).doClick() }
        val transcript = ui.textComponent("//div[@accessiblename='Agent conversation']")
        waitFor("The agent answers", 60.seconds, getter = { transcript.text }) { "The script stopped with exit code 3." in it }
        val request = requests.single()
        check("Why did the run fail?" in request && "Text from Console: Greeting" in request && "hello from the console" in request) { request }
      }
    }
    finally {
      server.stop(0)
    }
  }
}
