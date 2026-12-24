package dev.restudio.data

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import dev.restudio.data.ai.AiEndpoint
import dev.restudio.data.ai.AiException
import dev.restudio.data.ai.AiProvider
import dev.restudio.data.ai.agent.AgentAttachments
import dev.restudio.data.ai.agent.AgentChat
import dev.restudio.data.ai.agent.AgentHost
import dev.restudio.data.ai.agent.AgentListener
import dev.restudio.data.ai.agent.AgentMessage
import dev.restudio.data.ai.agent.AgentReply
import dev.restudio.data.ai.agent.AgentRunConfiguration
import dev.restudio.data.ai.agent.AgentRunFormat
import dev.restudio.data.ai.agent.AgentRunResult
import dev.restudio.data.ai.agent.AgentRole
import dev.restudio.data.ai.agent.AgentSession
import dev.restudio.data.ai.agent.AgentSetup
import dev.restudio.data.ai.agent.AgentToolCall
import dev.restudio.data.ai.agent.AgentTestResult
import dev.restudio.data.ai.agent.AgentToolResult
import dev.restudio.data.ai.agent.AgentTools
import dev.restudio.data.ai.agent.CommandResult
import junit.framework.TestCase
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/** The coding agent without a real model: the request format, the streamed tool calls, the tools and the loop. */
class AgentTest : TestCase() {
  private lateinit var root: Path
  private val edits = mutableListOf<String>()
  private val commands = mutableListOf<String>()
  private var acceptEdits = true
  private var acceptCommands = true

  private val host = object : AgentHost {
    override fun approveEdit(path: Path, before: String?, after: String): Boolean {
      edits.add(root.relativize(path).toString())
      return acceptEdits
    }

    override fun approveCommand(command: String): Boolean {
      commands.add(command)
      return acceptCommands
    }
  }

  override fun setUp() {
    super.setUp()
    root = Files.createTempDirectory("agent-test")
    Files.createDirectories(root.resolve("src"))
    Files.writeString(root.resolve("src/Main.kt"), "fun main() {\n  println(\"hello\")\n}\n")
    Files.writeString(root.resolve("src/Util.kt"), "val a = 1\nval a = 1\n")
    Files.createDirectories(root.resolve("node_modules/x"))
    Files.writeString(root.resolve("node_modules/x/index.js"), "hello")
  }

  override fun tearDown() {
    root.toFile().deleteRecursively()
    super.tearDown()
  }

  private fun tools(allowed: List<String> = emptyList()) = AgentTools(root, host, { allowed })

  private fun call(name: String, arguments: String) = tools().call(AgentToolCall("1", name, arguments))

  fun `test the system prompt names the model of the settings`() {
    val prompt = AgentSession.systemPrompt("/p", "Mac OS X", model = "TEE/qwen4-35b-a3b")
    assertTrue(prompt.contains("The model of this agent is TEE/qwen4-35b-a3b."))
    assertFalse(AgentSession.systemPrompt("/p", "Mac OS X").contains("The model of this agent"))
  }

  fun `test the file tools stay in the project and skip the build folders`() {
    val list = call("list_files", "{}").text
    assertTrue(list, list.contains("src/"))
    assertFalse(list, list.contains("node_modules"))
    assertEquals("src/Main.kt\nsrc/Util.kt", call("list_files", """{"pattern":"**/*.kt"}""").text)
    val outside = call("read_file", """{"path":"../etc/passwd"}""")
    assertTrue(outside.isError)
    assertTrue(outside.text, outside.text.contains("outside the project"))
    assertTrue(call("read_file", """{"path":"/etc/passwd"}""").isError)

    val read = call("read_file", """{"path":"src/Main.kt","start_line":2,"line_count":1}""").text
    assertTrue(read, read.startsWith("2\t  println(\"hello\")"))
    assertTrue(read, read.contains("start_line=3"))

    val hits = call("search", """{"text":"hello"}""").text
    assertEquals("src/Main.kt:2: println(\"hello\")", hits)
    assertEquals("src/Util.kt:1: val a = 1\nsrc/Util.kt:2: val a = 1", call("search", """{"text":"va[l] a","regex":true}""").text)
    assertTrue(call("read_file", "not json").isError)
  }

  fun `test an edit needs a unique text and the approval`() {
    val twice = call("edit_file", """{"path":"src/Util.kt","old_text":"val a = 1","new_text":"val b = 2"}""")
    assertTrue(twice.text, twice.isError && twice.text.contains("more than once"))
    val missing = call("edit_file", """{"path":"src/Main.kt","old_text":"nothing","new_text":"x"}""")
    assertTrue(missing.isError)

    acceptEdits = false
    assertEquals(AgentTools.REJECTED, call("edit_file", """{"path":"src/Main.kt","old_text":"hello","new_text":"world"}""").text)
    assertTrue(Files.readString(root.resolve("src/Main.kt")).contains("hello"))

    acceptEdits = true
    // The model changed the spaces at the line end. The second try ignores them.
    val edit = call("edit_file", """{"path":"src/Main.kt","old_text":"fun main() {  \n  println(\"hello\")","new_text":"fun main() {\n  println(\"world\")"}""")
    assertFalse(edit.text, edit.isError)
    assertEquals("fun main() {\n  println(\"world\")\n}\n", Files.readString(root.resolve("src/Main.kt")))

    assertEquals("Created src/new/File.kt.", call("write_file", """{"path":"src/new/File.kt","content":"x"}""").text)
    assertEquals("x", Files.readString(root.resolve("src/new/File.kt")))
    assertEquals(listOf("src/Main.kt", "src/Main.kt", "src/new/File.kt"), edits)
  }

  fun `test commands need the approval unless they are allowed`() {
    assertTrue(AgentTools.isAllowed("git status", listOf("git status")))
    assertTrue(AgentTools.isAllowed("git status --short", listOf("git status")))
    assertFalse(AgentTools.isAllowed("git statusx", listOf("git status")))
    assertFalse(AgentTools.isAllowed("git status; rm -rf /", listOf("git status")))
    assertFalse(AgentTools.isAllowed("git status && rm x", listOf("git status")))
    assertFalse(AgentTools.isAllowed("ls > out", listOf("ls")))
    assertFalse(AgentTools.isAllowed("ls $(rm x)", listOf("ls")))

    val allowed = tools(listOf("echo")).call(AgentToolCall("1", "run_command", """{"command":"echo hi"}"""))
    assertEquals("Exit code 0.\nhi\n", allowed.text)
    assertTrue(commands.isEmpty())

    acceptCommands = false
    assertEquals(AgentTools.REJECTED, call("run_command", """{"command":"touch made"}""").text)
    assertFalse(Files.exists(root.resolve("made")))
    acceptCommands = true
    assertTrue(call("run_command", """{"command":"exit 3"}""").text.startsWith("Exit code 3."))
    assertEquals(listOf("touch made", "exit 3"), commands)
    val slow = call("run_command", """{"command":"sleep 5","timeout_seconds":1}""").text
    assertTrue(slow, slow.contains("did not stop in 1 seconds"))
  }

  fun `test the ssh command line`() {
    assertEquals(
      listOf("ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=15", "vm", "cd '/srv/my app' && tshark -c 1"),
      AgentHost.sshCommand("vm", "/srv/my app", "tshark -c 1"),
    )
    assertEquals("uptime", AgentHost.sshCommand("vm", "", "uptime").last())
    assertEquals("'it'\\''s'", AgentHost.shellQuote("it's"))
  }

  fun `test run_remote exists only with an SSH server`() {
    assertFalse(tools().definitions().any { it.name == "run_remote" })
    assertTrue(call("run_remote", """{"command":"uptime"}""").isError)
    val remote = mutableListOf<String>()
    val sshHost = object : AgentHost by host {
      override fun runRemote(host: String, folder: String, command: String, timeoutSeconds: Long): CommandResult {
        remote.add("$host|$folder|$command")
        return CommandResult(0, "up 3 days")
      }

      override fun approveRemoteCommand(host: String, command: String): Boolean {
        commands.add("$host: $command")
        return true
      }
    }
    val tools = AgentTools(root, sshHost, { emptyList() }, null, { "vm" }, { "/srv" })
    val definition = tools.definitions().single { it.name == "run_remote" }
    assertTrue(definition.description, definition.description.contains("vm") && definition.description.contains("/srv"))
    assertEquals("Exit code 0.\nup 3 days", tools.call(AgentToolCall("1", "run_remote", """{"command":"uptime"}""")).text)
    assertEquals(listOf("vm|/srv|uptime"), remote)
    assertEquals(listOf("vm: uptime"), commands)
  }

  fun `test attachments go into the message or give their path`() {
    val outside = Files.createTempDirectory("agent-attach")
    try {
      val notes = Files.writeString(outside.resolve("notes.txt"), "line one\nline two")
      val capture = Files.write(outside.resolve("trace.pcap"), byteArrayOf(0xd4.toByte(), 0xc3.toByte(), 0xb2.toByte(), 0xa1.toByte(), 0, 2, 0, 4))
      val message = AgentAttachments.message("Look at these.", listOf(notes, capture))
      assertTrue(message, message.startsWith("Look at these."))
      assertTrue(message, message.contains("Attached file $notes (2 lines):\n```\nline one\nline two\n```"))
      assertTrue(message, message.contains("Attached file $capture (binary, 8 bytes). It is not in this message."))
      // A file larger than the inline room gives only its path.
      assertTrue(AgentAttachments.message("x", listOf(notes), inlineChars = 5).contains("(large, 17 bytes)"))

      // The tools read an attached file outside the project, but no other file outside the project.
      val attached = setOf(notes, outside.resolve("sub"))
      val tools = AgentTools(root, host, { emptyList() }, null, { "" }, { "" }, { attached })
      val read = tools.call(AgentToolCall("1", "read_file", """{"path":"$notes"}"""))
      assertFalse(read.text, read.isError)
      assertTrue(read.text.contains("line two"))
      assertTrue(tools.call(AgentToolCall("2", "read_file", """{"path":"$capture"}""")).isError)
      assertTrue(tools.call(AgentToolCall("3", "search", """{"text":"two","path":"$notes"}""")).text.contains("line two"))
      assertTrue(tools.call(AgentToolCall("4", "edit_file", """{"path":"$notes","old_text":"one","new_text":"1"}""")).isError)
    }
    finally {
      outside.toFile().deleteRecursively()
    }
  }

  fun `test the reasoning is separate from the answer`() {
    val text = StringBuilder()
    val thinking = StringBuilder()
    val splitter = AgentChat.ThinkSplitter({ text.append(it) }, { thinking.append(it) })
    // A tag can arrive in parts.
    listOf("Hi <thi", "nk>I plan", " the edit.</th", "ink>Done.").forEach(splitter::accept)
    splitter.finish()
    assertEquals("Hi Done.", text.toString())
    assertEquals("I plan the edit.", thinking.toString())
  }

  fun `test code blocks are separate and lose the language line`() {
    val text = StringBuilder()
    val code = StringBuilder()
    val splitter = dev.restudio.data.ai.agent.TagSplitter("```", "```", { text.append(it) }, { code.append(it) }, dropOpenLine = true)
    listOf("Run this:\n``", "`kot", "lin\nfun main() {}\n`", "``\nDone.").forEach(splitter::accept)
    splitter.finish()
    assertEquals("Run this:\n\nDone.", text.toString())
    assertEquals("fun main() {}\n", code.toString())

    // Text after the fence without a short first line stays.
    val inline = StringBuilder()
    val other = dev.restudio.data.ai.agent.TagSplitter("```", "```", {}, { inline.append(it) }, dropOpenLine = true)
    other.accept("```" + "x".repeat(40) + "```")
    other.finish()
    assertEquals("x".repeat(40), inline.toString())
  }

  fun `test chats are saved, listed and deleted`() {
    val folder = Files.createTempDirectory("agent-chats")
    try {
      val store = dev.restudio.data.ai.agent.AgentChatStore(folder.resolve("project"))
      assertEquals(emptyList<Any>(), store.list())
      val messages = listOf(
        AgentMessage(AgentRole.USER, "Fix the \"typo\"\nnow"),
        AgentMessage(AgentRole.ASSISTANT, "", listOf(AgentToolCall("call_1", "read_file", "{\"path\":\"a.txt\"}"))),
        AgentMessage(AgentRole.TOOL, "1: text", callId = "call_1", toolName = "read_file"),
      )
      val transcript = listOf(
        dev.restudio.data.ai.agent.AgentTranscriptPart("USER", "Fix the typo\n"),
        dev.restudio.data.ai.agent.AgentTranscriptPart("FILE", "a.txt", "/project/a.txt"),
      )
      val first = dev.restudio.data.ai.agent.AgentSavedChat("one", "First", 1, 10, messages, transcript, listOf("/tmp/trace.pcap"),
                                                            dev.restudio.data.ai.agent.AgentUsageTotals(3, 45_000, 900, 20_000, 100, 0.0123, 1, 500, 0.011),
                                                            listOf(dev.restudio.data.ai.agent.AgentFileChange("a.txt", 3, 1, false)))
      store.save(first)
      store.save(first.copy(id = "two", title = "Second", updated = 20, messages = emptyList()))
      assertEquals(listOf("two", "one"), store.list().map { it.id })
      assertEquals(first, store.load("one"))
      store.delete("two")
      assertEquals(listOf("one"), store.list().map { it.id })
      assertEquals("A long first line that has more than sixty characters in it,…", dev.restudio.data.ai.agent.AgentChatStore.title("\n  A long first line that has more than sixty characters in it, so it is cut\nsecond"))
    }
    finally {
      folder.toFile().deleteRecursively()
    }
  }

  fun `test the project instructions go into the prompt`() {
    assertEquals("", AgentSession.projectInstructions(root))
    Files.writeString(root.resolve("AGENTS.md"), "Use tabs.")
    Files.createDirectories(root.resolve(".restudio"))
    Files.writeString(root.resolve(".restudio/agent.md"), "Run make test.")
    val text = AgentSession.projectInstructions(root)
    assertTrue(text, text.startsWith("The project has these instructions."))
    assertTrue(text, text.indexOf("From .restudio/agent.md:\nRun make test.") < text.indexOf("From AGENTS.md:\nUse tabs."))
    Files.writeString(root.resolve("CLAUDE.md"), "x".repeat(AgentSession.MAX_INSTRUCTIONS))
    assertTrue(AgentSession.projectInstructions(root).endsWith("[The rest of the instructions is cut.]"))
  }

  fun `test stop ends a running command`() {
    if (System.getProperty("os.name").startsWith("Windows")) return
    val started = System.nanoTime()
    val result = AgentHost.runShell("echo begin; sleep 30", root, 60, cancelled = { System.nanoTime() - started > 500_000_000L })
    val seconds = (System.nanoTime() - started) / 1e9
    assertTrue("took $seconds s", seconds < 5)
    assertNull(result.exitCode)
    assertTrue(result.output, result.output.contains("begin") && result.output.contains("[The user stopped the command.]"))
  }

  fun `test the web tools search and read pages`() {
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/search") { exchange ->
      val body = """{"results":[{"title":"Kotlin docs","url":"http://127.0.0.1:${server.address.port}/page","content":"The language"}]}"""
      exchange.responseHeaders.add("Content-Type", "application/json")
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { it.write(body.toByteArray()) }
    }
    server.createContext("/page") { exchange ->
      val body = "<html><head><style>p{}</style><script>alert(1)</script></head><body><h1>Title &amp; more</h1>" +
        "<p>First <b>line</b>.</p><ul><li>one</li><li>two</li></ul><a href=\"https://example.org/x\">link</a></body></html>"
      exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { it.write(body.toByteArray()) }
    }
    server.start()
    try {
      val asked = CopyOnWriteArrayList<String>()
      var allow = true
      val webHost = object : AgentHost by host {
        override fun approveWeb(what: String): Boolean = allow.also { asked.add(what) }
      }
      val web = dev.restudio.data.ai.agent.AgentWeb({ dev.restudio.data.ai.agent.AgentSearchProvider.SEARXNG }, { "http://127.0.0.1:${server.address.port}/" })
      val tools = AgentTools(root, webHost, web = web)
      assertTrue(tools.definitions().map { it.name }.containsAll(listOf("web_search", "web_fetch")))

      val found = tools.call(AgentToolCall("1", "web_search", """{"query":"kotlin docs"}"""))
      assertFalse(found.text, found.isError)
      assertEquals("1. Kotlin docs\n   http://127.0.0.1:${server.address.port}/page\n   The language", found.text)

      val page = tools.call(AgentToolCall("2", "web_fetch", """{"url":"http://127.0.0.1:${server.address.port}/page"}"""))
      assertFalse(page.text, page.isError)
      assertEquals("Page http://127.0.0.1:${server.address.port}/page\n\n# Title & more\nFirst line.\n\n- one\n- two\nlink (https://example.org/x)", page.text)
      assertEquals(listOf("search: kotlin docs", "http://127.0.0.1:${server.address.port}/page"), asked)

      allow = false
      assertTrue(tools.call(AgentToolCall("3", "web_fetch", """{"url":"http://127.0.0.1:${server.address.port}/page"}""")).text.contains("rejected"))
      assertTrue(tools.call(AgentToolCall("4", "web_fetch", """{"url":"file:///etc/passwd"}""")).isError)

      val off = AgentTools(root, webHost, web = dev.restudio.data.ai.agent.AgentWeb({ dev.restudio.data.ai.agent.AgentSearchProvider.OFF }))
      assertFalse(off.definitions().any { it.name.startsWith("web_") })
    }
    finally {
      server.stop(0)
    }
  }

  fun `test the GitHub code search sends the token and shows the matches`() {
    val requests = CopyOnWriteArrayList<String>()
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/search/code") { exchange ->
      requests.add(exchange.requestURI.rawQuery + " " + exchange.requestHeaders.getFirst("Authorization"))
      val body = """{"total_count":1,"items":[{"path":"src/Main.kt","html_url":"https://github.com/o/r/blob/main/src/Main.kt",""" +
        """"repository":{"full_name":"o/r"},"text_matches":[{"fragment":"fun main() {\n  runReadActionBlocking { }\n}"}]}]}"""
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { it.write(body.toByteArray()) }
    }
    server.start()
    try {
      val api = "http://127.0.0.1:${server.address.port}"
      val web = dev.restudio.data.ai.agent.AgentWeb({ dev.restudio.data.ai.agent.AgentSearchProvider.DUCKDUCKGO }, githubApi = api, githubToken = { "secret" })
      val result = AgentTools(root, host, web = web).call(AgentToolCall("1", "code_search", """{"query":"runReadActionBlocking","language":"kotlin"}"""))
      assertFalse(result.text, result.isError)
      assertTrue(result.text, result.text.contains("1. o/r: src/Main.kt\n   https://github.com/o/r/blob/main/src/Main.kt\n   fun main() {\n     runReadActionBlocking { }"))
      assertEquals(listOf("per_page=10&q=runReadActionBlocking+language%3Akotlin Bearer secret"), requests)

      val noToken = dev.restudio.data.ai.agent.AgentWeb({ dev.restudio.data.ai.agent.AgentSearchProvider.DUCKDUCKGO }, githubApi = api, githubToken = { null })
      val error = AgentTools(root, host, web = noToken).call(AgentToolCall("2", "code_search", """{"query":"x"}"""))
      assertTrue(error.text, error.isError && error.text.contains("Settings | Version Control | GitHub"))
    }
    finally {
      server.stop(0)
    }
  }

  fun `test the DuckDuckGo results are read`() {
    val html = """
      <div class="result"><a rel="nofollow" class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fkotlinlang.org%2Fdocs%2F&amp;rut=x">Kotlin <b>Docs</b></a>
      <a class="result__snippet" href="x">The <b>Kotlin</b> &amp; Java docs</a></div>
      <div class="result"><a class="result__a" href="https://duckduckgo.com/y.js?ad=1">Ad</a><a class="result__snippet" href="y">buy</a></div>
    """
    val results = dev.restudio.data.ai.agent.AgentWeb.parseDuckDuckGo(html)
    assertEquals(listOf(dev.restudio.data.ai.agent.AgentSearchResult("Kotlin Docs", "https://kotlinlang.org/docs/", "The Kotlin & Java docs")), results)
  }

  fun `test the plan mode gives no changing tools`() {
    var plan = true
    val tools = AgentTools(root, host, readOnly = { plan })
    val names = tools.definitions().map { it.name }
    assertTrue(names.containsAll(listOf("list_files", "read_file", "search")))
    assertFalse(names.any { it in AgentTools.CHANGING_TOOLS })
    Files.writeString(root.resolve("a.txt"), "one")
    val edit = tools.call(AgentToolCall("1", "edit_file", """{"path":"a.txt","old_text":"one","new_text":"two"}"""))
    assertTrue(edit.text, edit.isError && edit.text.contains("plan mode"))
    assertTrue(tools.call(AgentToolCall("2", "run_command", """{"command":"ls"}""")).isError)
    assertEquals("one", Files.readString(root.resolve("a.txt")))
    plan = false
    assertTrue(tools.definitions().any { it.name == "edit_file" })
  }

  fun `test a running command gives its output early`() {
    if (System.getProperty("os.name").startsWith("Windows")) return
    val parts = CopyOnWriteArrayList<Pair<Long, String>>()
    val started = System.nanoTime()
    val result = AgentHost.runShell("echo first; sleep 2; echo second", root, 30, { false }) { parts.add((System.nanoTime() - started) to it) }
    assertEquals(0, result.exitCode)
    val first = parts.firstOrNull { "first" in it.second }
    assertNotNull(parts.toString(), first)
    assertTrue("first came after ${first!!.first / 1e9} s", first.first < 1_800_000_000L)
  }

  fun `test a long output keeps the start and the end`() {
    val output = "START\n" + "x".repeat(50_000) + "\nEND"
    val short = AgentTools.shorten(output)
    assertTrue(short.length < 13_000)
    assertTrue(short.startsWith("START"))
    assertTrue(short.endsWith("END"))
    assertTrue(short.contains("characters are not shown"))
    assertEquals("short", AgentTools.shorten("short"))
  }

  fun `test the reasoning effort is sent only when it is set`() {
    val endpoint = AiEndpoint(AiProvider.OPENAI_COMPATIBLE, "http://x/v1", "m", null, 100)
    assertFalse(AgentChat(endpoint).body("s", emptyList(), emptyList()).has("reasoning_effort"))
    assertEquals("high", AgentChat(endpoint, reasoningEffort = "high").body("s", emptyList(), emptyList()).get("reasoning_effort").asString)
  }

  fun `test the OpenAI request has the tools and the tool results`() {
    val chat = AgentChat(AiEndpoint(AiProvider.OPENAI_COMPATIBLE, "http://x/v1", "qwen", null, 1000))
    val messages = listOf(
      AgentMessage(AgentRole.USER, "fix it"),
      AgentMessage(AgentRole.ASSISTANT, "", listOf(AgentToolCall("c1", "read_file", """{"path":"a"}"""))),
      AgentMessage(AgentRole.TOOL, "1\tx", callId = "c1", toolName = "read_file"),
    )
    val body = chat.body("sys", messages, tools().definitions())
    val sent = body.getAsJsonArray("messages")
    assertEquals(listOf("system", "user", "assistant", "tool"), sent.map { it.asJsonObject.get("role").asString })
    val call = sent[2].asJsonObject.getAsJsonArray("tool_calls")[0].asJsonObject
    assertEquals("read_file", call.getAsJsonObject("function").get("name").asString)
    assertEquals("c1", sent[3].asJsonObject.get("tool_call_id").asString)
    val tool = body.getAsJsonArray("tools")[0].asJsonObject
    assertEquals("function", tool.get("type").asString)
    assertEquals("list_files", tool.getAsJsonObject("function").get("name").asString)
  }

  fun `test the Anthropic request joins the tool results`() {
    val chat = AgentChat(AiEndpoint(AiProvider.ANTHROPIC, "http://x", "claude", null, 1000))
    val messages = listOf(
      AgentMessage(AgentRole.USER, "fix it"),
      AgentMessage(AgentRole.ASSISTANT, "Looking.", listOf(AgentToolCall("a", "read_file", """{"path":"a"}"""), AgentToolCall("b", "search", """{"text":"x"}"""))),
      AgentMessage(AgentRole.TOOL, "A", callId = "a"),
      AgentMessage(AgentRole.TOOL, "B", callId = "b"),
    )
    val sent = chat.body("sys", messages, emptyList()).getAsJsonArray("messages")
    assertEquals(3, sent.size())
    val use = sent[1].asJsonObject.getAsJsonArray("content")
    assertEquals(listOf("text", "tool_use", "tool_use"), use.map { it.asJsonObject.get("type").asString })
    assertEquals("a", use[1].asJsonObject.getAsJsonObject("input").get("path").asString)
    val results = sent[2].asJsonObject.getAsJsonArray("content")
    assertEquals(listOf("a", "b"), results.map { it.asJsonObject.get("tool_use_id").asString })
  }

  fun `test a call written as text is read`() {
    val reply = AgentChat.textCalls(AgentReply("I read it.\n<tool_call>\n{\"name\": \"read_file\", \"arguments\": {\"path\": \"a.kt\"}}\n</tool_call>", emptyList(), "stop"))
    assertEquals("I read it.", reply.text)
    assertEquals("read_file", reply.calls.single().name)
    assertEquals("a.kt", JsonParser.parseString(reply.calls.single().arguments).asJsonObject.get("path").asString)
  }

  fun `test the loop runs the streamed tool calls until the answer`() {
    val requests = CopyOnWriteArrayList<JsonObject>()
    // The first answer streams a call in parts, like llama-server. The second answer is the summary.
    val answers = listOf(
      listOf(
        """{"choices":[{"index":0,"delta":{"role":"assistant","content":null,"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"read_file","arguments":""}}]}}]}""",
        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"path\": \"src/"}}]}}]}""",
        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"Main.kt\"}"}}]}}]}""",
        """{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
      ),
      listOf(
        """{"choices":[{"index":0,"delta":{"content":"The file "}}]}""",
        """{"choices":[{"index":0,"delta":{"content":"prints hello."}}]}""",
        """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
      ),
    )
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      requests.add(JsonParser.parseString(exchange.requestBody.readAllBytes().decodeToString()).asJsonObject)
      val events = answers[(requests.size - 1).coerceAtMost(answers.size - 1)]
      val body = events.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"
      exchange.responseHeaders.add("Content-Type", "text/event-stream")
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { it.write(body.toByteArray()) }
    }
    server.start()
    try {
      val endpoint = AiEndpoint(AiProvider.OPENAI_COMPATIBLE, "http://127.0.0.1:${server.address.port}/v1", "qwen", null, 500)
      val session = AgentSession()
      val answer = StringBuilder()
      val results = mutableListOf<AgentToolResult>()
      session.run(AgentSetup(AgentChat(endpoint), tools(), "sys", 5, 8_000, 500), "What does Main.kt print?", object : AgentListener {
        override fun onText(text: String) {
          answer.append(text)
        }
        override fun onToolResult(call: AgentToolCall, result: AgentToolResult) {
          results.add(result)
        }
      })
      assertEquals("The file prints hello.", answer.toString())
      assertTrue(results.single().text, results.single().text.contains("println(\"hello\")"))
      assertEquals(2, requests.size)
      val second = requests[1].getAsJsonArray("messages")
      assertEquals("tool", second.last().asJsonObject.get("role").asString)
      assertEquals("call_1", second.last().asJsonObject.get("tool_call_id").asString)
      assertEquals(listOf(AgentRole.USER, AgentRole.ASSISTANT, AgentRole.TOOL, AgentRole.ASSISTANT), session.messages.map { it.role })
    }
    finally {
      server.stop(0)
    }
  }

  fun `test an HTTP error of the server is an AI error`() {
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      val body = """{"error":{"message":"tools param requires --jinja flag"}}""".toByteArray()
      exchange.sendResponseHeaders(500, body.size.toLong())
      exchange.responseBody.use { it.write(body) }
    }
    server.start()
    try {
      val chat = AgentChat(AiEndpoint(AiProvider.OPENAI_COMPATIBLE, "http://127.0.0.1:${server.address.port}/v1", "m", null, 100))
      try {
        chat.send("sys", listOf(AgentMessage(AgentRole.USER, "x")), tools().definitions())
        fail("no error")
      }
      catch (error: AiException) {
        assertTrue(error.message, error.message!!.contains("--jinja"))
      }
    }
    finally {
      server.stop(0)
    }
  }

  fun `test old tool outputs go first when the context is full`() {
    val big = ("x".repeat(80) + "\n").repeat(100)
    var trimmed = false
    val session = AgentSession()
    Files.writeString(root.resolve("src/Main.kt"), big)
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    var count = 0
    server.createContext("/v1/chat/completions") { exchange ->
      val request = JsonParser.parseString(exchange.requestBody.readAllBytes().decodeToString()).asJsonObject
      assertTrue(request.getAsJsonArray("messages").size() > 1)
      val event = if (count++ % 2 == 0) {
        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"c$count","function":{"name":"read_file","arguments":"{\"path\":\"src/Main.kt\"}"}}]},"finish_reason":"tool_calls"}]}"""
      }
      else """{"choices":[{"index":0,"delta":{"content":"done"},"finish_reason":"stop"}]}"""
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { it.write("data: $event\n\n".toByteArray()) }
    }
    server.start()
    try {
      val endpoint = AiEndpoint(AiProvider.OPENAI_COMPATIBLE, "http://127.0.0.1:${server.address.port}/v1", "m", null, 500)
      val setup = AgentSetup(AgentChat(endpoint), tools(), "sys", 5, 5_000, 500)
      val listener = object : AgentListener {
        override fun onContextTrimmed(tokens: Int) {
          trimmed = true
        }
      }
      session.run(setup, "first", listener)
      session.run(setup, "second", listener)
      assertTrue(trimmed)
      // The first read result was replaced, the newest one stays complete.
      val tools = session.messages.filter { it.role == AgentRole.TOOL }
      assertEquals(AgentSession.REMOVED, tools.first().text)
      assertTrue(tools.last().text.length > 1_000)
      assertTrue(session.usedTokens <= 5_000)
    }
    finally {
      server.stop(0)
    }
  }

  fun `test the old turns become a summary when the context is full`() {
    val requests = CopyOnWriteArrayList<JsonObject>()
    var summaries = 0
    val session = AgentSession()
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      val request = JsonParser.parseString(exchange.requestBody.readAllBytes().decodeToString()).asJsonObject
      requests.add(request)
      val system = request.getAsJsonArray("messages")[0].asJsonObject.get("content").asString
      val text = if (system.startsWith("You summarize")) "The user asked about the parser. It is in Parser.kt." else "y".repeat(12_000)
      val event = """{"choices":[{"index":0,"delta":{"content":"$text"},"finish_reason":"stop"}]}"""
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { it.write("data: $event\n\n".toByteArray()) }
    }
    server.start()
    try {
      val endpoint = AiEndpoint(AiProvider.OPENAI_COMPATIBLE, "http://127.0.0.1:${server.address.port}/v1", "m", null, 500)
      // Each answer has about 3,000 tokens, so the third task does not fit with the two answers before it.
      val setup = AgentSetup(AgentChat(endpoint), tools(), "sys", 5, 7_000, 500)
      val listener = object : AgentListener {
        override fun onSummary(text: String) {
          summaries++
        }
      }
      session.run(setup, "Where is the parser?", listener)
      session.run(setup, "Explain it.", listener)
      session.run(setup, "Now fix the bug.", listener)
      assertTrue(summaries >= 1)
      // The summary request has no tools and gets the old turns.
      val summary = requests.first { it.getAsJsonArray("messages")[0].asJsonObject.get("content").asString.startsWith("You summarize") }
      assertNull(summary.get("tools"))
      assertTrue(summary.toString().contains("Where is the parser?"))
      // The conversation starts with the summary and the new task, in one user message.
      val first = session.messages.first()
      assertEquals(AgentRole.USER, first.role)
      assertTrue(first.text, first.text.startsWith(AgentSession.SUMMARY_PREFIX + "The user asked about the parser."))
      assertTrue(first.text, first.text.endsWith(AgentSession.SUMMARY_TASK + "Now fix the bug."))
      assertEquals(1, summaries)
      assertTrue(session.usedTokens <= 7_000)
    }
    finally {
      server.stop(0)
    }
  }

  fun `test compact puts the whole chat into a summary`() {
    val session = AgentSession()
    session.restore(listOf(
      AgentMessage(AgentRole.USER, "Add a test."),
      AgentMessage(AgentRole.ASSISTANT, "", listOf(AgentToolCall("c1", "read_file", "{\"path\":\"A.kt\"}"))),
      AgentMessage(AgentRole.TOOL, "class A", callId = "c1", toolName = "read_file"),
      AgentMessage(AgentRole.ASSISTANT, "I added ATest."),
    ))
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    var body = ""
    server.createContext("/v1/chat/completions") { exchange ->
      body = exchange.requestBody.readAllBytes().decodeToString()
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { it.write("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ATest exists now.\"},\"finish_reason\":\"stop\"}]}\n\n".toByteArray()) }
    }
    server.start()
    try {
      val endpoint = AiEndpoint(AiProvider.OPENAI_COMPATIBLE, "http://127.0.0.1:${server.address.port}/v1", "m", null, 500)
      assertTrue(session.compact(AgentSetup(AgentChat(endpoint), tools(), "sys", 5, 8_000, 500), object : AgentListener {}))
      assertTrue(body, body.contains("[Tool call read_file") && body.contains("[Result of read_file] class A"))
      assertEquals(listOf(AgentRole.USER, AgentRole.ASSISTANT), session.messages.map { it.role })
      assertEquals(AgentSession.SUMMARY_PREFIX + "ATest exists now.", session.messages[0].text)
      assertFalse(AgentSession().compact(AgentSetup(AgentChat(endpoint), tools(), "sys", 5, 8_000, 500), object : AgentListener {}))
    }
    finally {
      server.stop(0)
    }
  }

  fun `test the shell runs in the project folder`() {
    val result: CommandResult = AgentHost.runShell("pwd", root, 10)
    assertEquals(0, result.exitCode)
    assertEquals(root.toRealPath().toString(), result.output.trim())
  }
  fun `test the model list of the service is read`() {
    val requests = CopyOnWriteArrayList<String>()
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/models") { exchange ->
      requests.add(exchange.requestURI.toString() + " " + exchange.requestHeaders.getFirst("Authorization") + " " + exchange.requestHeaders.getFirst("x-api-key"))
      val body = """{"object":"list","data":[{"id":"qwen4-local","object":"model"},{"id":"llama3.1","object":"model"}]}"""
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { it.write(body.toByteArray()) }
    }
    server.start()
    try {
      val base = "http://127.0.0.1:${server.address.port}"
      val openAi = dev.restudio.data.ai.AiClient(dev.restudio.data.ai.AiEndpoint(dev.restudio.data.ai.AiProvider.OPENAI_COMPATIBLE, "$base/v1/", "", "key", 1))
      assertEquals(listOf("llama3.1", "qwen4-local"), openAi.models())
      val anthropic = dev.restudio.data.ai.AiClient(dev.restudio.data.ai.AiEndpoint(dev.restudio.data.ai.AiProvider.ANTHROPIC, base, "", "key", 1))
      assertEquals(listOf("llama3.1", "qwen4-local"), anthropic.models())
      assertEquals(listOf("/v1/models Bearer key null", "/v1/models?limit=1000 null key"), requests)

      val missing = dev.restudio.data.ai.AiClient(dev.restudio.data.ai.AiEndpoint(dev.restudio.data.ai.AiProvider.OPENAI_COMPATIBLE, "$base/none", "", null, 1))
      val error = runCatching { missing.models() }.exceptionOrNull()
      assertTrue(error.toString(), error is dev.restudio.data.ai.AiException && error.message.orEmpty().contains("404"))
    }
    finally {
      server.stop(0)
    }
  }

  fun `test the Ollama model list is read`() {
    assertEquals(listOf("llama3.1:8b", "qwen3:4b"), dev.restudio.data.ai.AiClient.parseModels("""{"models":[{"name":"qwen3:4b","model":"qwen3:4b"},{"name":"llama3.1:8b","model":"llama3.1:8b"}]}"""))
    assertTrue(runCatching { dev.restudio.data.ai.AiClient.parseModels("<html>") }.exceptionOrNull() is dev.restudio.data.ai.AiException)
  }

  fun `test the user instructions go into the system prompt`() {
    assertEquals("", AgentSession.userInstructions("  \n "))
    assertEquals("The user has these instructions for each task. Follow them.\n\nAnswer in Turkish.", AgentSession.userInstructions(" Answer in Turkish.\n"))
    val long = AgentSession.userInstructions("x".repeat(AgentSession.MAX_INSTRUCTIONS + 10))
    assertTrue(long.endsWith("[The rest of the instructions is cut.]"))
  }

  fun `test the file list of the @ popup shows the root files first`() {
    assertEquals(listOf("README.md", "build.gradle", "src/Main.kt", "src/a/B.kt"),
                 dev.restudio.data.ai.agent.AgentMentions.sort(listOf("src/a/B.kt", "src/Main.kt", "README.md", "build.gradle", "README.md")))
  }
  fun `test a code block end is reported`() {
    val events = mutableListOf<String>()
    val splitter = dev.restudio.data.ai.agent.TagSplitter("```", "```", { events.add("out:$it") }, { events.add("in:$it") }, dropOpenLine = true, onClose = { events.add("close") })
    splitter.accept("a\n``")
    splitter.accept("`kotlin\nx\n```\nb\n```\ny")
    splitter.finish()
    assertEquals(listOf("out:a\n", "in:x\n", "close", "out:\nb\n", "in:y", "close"), events)
  }

  fun `test the IDE problems reach the model`() {
    Files.writeString(root.resolve("Broken.kt"), "fun main( {\n}\n")
    val problems = object : AgentHost by host {
      var asked = mutableListOf<Boolean>()
      override fun problems(path: java.nio.file.Path, warnings: Boolean): List<dev.restudio.data.ai.agent.AgentProblem> {
        asked.add(warnings)
        return if (warnings) listOf(dev.restudio.data.ai.agent.AgentProblem(2, "WARNING", "Unused"), dev.restudio.data.ai.agent.AgentProblem(1, "ERROR", "')' expected"))
        else listOf(dev.restudio.data.ai.agent.AgentProblem(1, "ERROR", "')' expected"))
      }
    }
    val tools = AgentTools(root, problems)
    val result = tools.call(AgentToolCall("1", "get_problems", """{"path":"Broken.kt"}"""))
    assertEquals("line 1: ERROR: ')' expected\nline 2: WARNING: Unused", result.text)

    val edit = tools.call(AgentToolCall("2", "edit_file", """{"path":"Broken.kt","old_text":"}","new_text":"}\n// end"}"""))
    assertEquals("Changed Broken.kt.\nThe IDE finds these errors in Broken.kt now:\nline 1: ERROR: ')' expected", edit.text)
    assertEquals(listOf(true, false), problems.asked)

    // A host without the IDE cannot check files, and an edit then gives no extra text.
    assertTrue(AgentTools(root, host).call(AgentToolCall("3", "get_problems", """{"path":"Broken.kt"}""")).isError)
    assertEquals("Changed Broken.kt.", AgentTools(root, host).call(AgentToolCall("4", "edit_file", """{"path":"Broken.kt","old_text":"// end","new_text":"// last"}""")).text)
  }

  fun `test the uncommitted changes reach the model`() {
    Files.createDirectories(root.resolve("src"))
    val changes = object : AgentHost by host {
      val folders = mutableListOf<java.nio.file.Path>()
      override fun changes(folder: java.nio.file.Path): String {
        folders.add(folder)
        return if (folder == root) "Index: src/A.kt\n--- a/src/A.kt\n+++ b/src/A.kt\n@@ -1 +1 @@\n-old\n+new\n" else ""
      }
    }
    val tools = AgentTools(root, changes)
    assertTrue(tools.definitions().any { it.name == "get_changes" })
    assertTrue(AgentTools(root, changes, readOnly = { true }).definitions().any { it.name == "get_changes" })
    assertTrue(tools.call(AgentToolCall("1", "get_changes", "{}")).text.contains("+new"))
    assertEquals("No uncommitted changes in src.", tools.call(AgentToolCall("2", "get_changes", """{"path":"src"}""")).text)
    assertEquals(listOf(root, root.resolve("src")), changes.folders)
    // A host without version control tells the model to use git.
    val error = AgentTools(root, host).call(AgentToolCall("3", "get_changes", "{}"))
    assertTrue(error.isError)
    assertTrue(error.text, "git diff" in error.text)
  }

  fun `test the agent runs a run configuration of the IDE`() {
    val runs = object : AgentHost by host {
      val ran = mutableListOf<Pair<String, Long>>()
      val asked = mutableListOf<String>()
      var accept = true
      override fun runConfigurations() = listOf(AgentRunConfiguration("All Tests", "JUnit"), AgentRunConfiguration("Server", "Application"))
      override fun approveRunConfiguration(name: String): Boolean {
        asked.add(name)
        return accept
      }
      override fun runConfiguration(name: String, timeoutSeconds: Long): AgentRunResult {
        ran.add(name to timeoutSeconds)
        return AgentRunResult(1, "Running tests\nBUILD FAILED\n", listOf(
          AgentTestResult("CartTest.adds", AgentTestResult.Status.PASSED),
          AgentTestResult("CartTest.removes", AgentTestResult.Status.FAILED, "expected:<1> but was:<2>\n\tat CartTest.removes(CartTest.kt:12)"),
          AgentTestResult("CartTest.later", AgentTestResult.Status.IGNORED),
        ))
      }
    }
    val tools = AgentTools(root, runs)
    assertTrue(tools.definitions().any { it.name == "list_run_configurations" })
    assertTrue(tools.definitions().any { it.name == "run_configuration" })
    // The plan mode can list the run configurations, but it cannot run them.
    val plan = AgentTools(root, runs, readOnly = { true })
    assertTrue(plan.definitions().any { it.name == "list_run_configurations" })
    assertFalse(plan.definitions().any { it.name == "run_configuration" })
    assertTrue(plan.call(AgentToolCall("0", "run_configuration", """{"name":"All Tests"}""")).isError)

    assertEquals("All Tests (JUnit)\nServer (Application)", tools.call(AgentToolCall("1", "list_run_configurations", "{}")).text)
    // The name can have another case. The run uses the real name.
    val result = tools.call(AgentToolCall("2", "run_configuration", """{"name":"all tests","timeout_seconds":30}"""))
    assertFalse(result.isError)
    assertEquals(listOf("All Tests"), runs.asked)
    assertEquals(listOf("All Tests" to 30L), runs.ran)
    assertTrue(result.text, result.text.startsWith("The run configuration All Tests stopped. Exit code 1."))
    assertTrue(result.text, "Tests: 1 passed, 1 failed, 1 ignored." in result.text)
    assertTrue(result.text, "- CartTest.removes\n  expected:<1> but was:<2>\n  at CartTest.removes(CartTest.kt:12)" in result.text)
    assertTrue(result.text, "Output:\nRunning tests\nBUILD FAILED" in result.text)

    val unknown = tools.call(AgentToolCall("3", "run_configuration", """{"name":"Deploy"}"""))
    assertTrue(unknown.isError)
    assertTrue(unknown.text, "list_run_configurations" in unknown.text)
    runs.accept = false
    assertEquals(AgentTools.REJECTED, tools.call(AgentToolCall("4", "run_configuration", """{"name":"Server"}""")).text)
    assertEquals(1, runs.ran.size)
    // A host without run configurations tells the model to use run_command.
    val none = AgentTools(root, host).call(AgentToolCall("5", "list_run_configurations", "{}"))
    assertTrue(none.isError)
    assertTrue(none.text, "run_command" in none.text)
  }

  fun `test a run that does not stop and many failed tests`() {
    val failed = (1..12).map { AgentTestResult("T.t$it", AgentTestResult.Status.FAILED, (1..20).joinToString("\n") { line -> "line $line" }) }
    val text = AgentRunFormat.format("Slow", AgentRunResult(null, "", failed), 60)
    assertTrue(text, text.startsWith("The run configuration Slow did not stop in 60 seconds and was stopped."))
    assertTrue(text, "Tests: 0 passed, 12 failed, 0 ignored." in text)
    assertTrue(text, "  [8 more lines]" in text)
    assertTrue(text, "[2 more failed tests.]" in text)
    assertFalse(text, "- T.t11" in text)
    assertTrue(text, text.endsWith("No output."))
    // A run without tests has no test line.
    assertFalse(AgentRunFormat.format("App", AgentRunResult(0, "hi"), 60).contains("Tests:"))
  }

  fun `test the token counts of the service are used`() {
    val requests = CopyOnWriteArrayList<JsonObject>()
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      requests.add(JsonParser.parseString(exchange.requestBody.readAllBytes().decodeToString()).asJsonObject)
      // Like OpenAI and llama-server: the counts come in one more event after the last choice.
      val body = listOf(
        """{"choices":[{"index":0,"delta":{"content":"Hi."},"finish_reason":null}]}""",
        """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
        """{"choices":[],"usage":{"prompt_tokens":6000,"completion_tokens":3,"total_tokens":6003}}""",
      ).joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { it.write(body.toByteArray()) }
    }
    server.start()
    try {
      val endpoint = AiEndpoint(AiProvider.OPENAI_COMPATIBLE, "http://127.0.0.1:${server.address.port}/v1", "m", null, 500)
      val reply = AgentChat(endpoint).send("sys", listOf(AgentMessage(AgentRole.USER, "Say hi.")), emptyList())
      assertEquals(6000, reply.promptTokens)
      assertEquals(3, reply.outputTokens)
      assertEquals(true, requests.single().getAsJsonObject("stream_options").get("include_usage").asBoolean)

      val session = AgentSession()
      session.run(AgentSetup(AgentChat(endpoint), tools(), "sys", 5, 8_000, 500), "Say hi.", object : AgentListener {})
      assertTrue(session.countedTokens)
      assertEquals(6003, session.usedTokens)
      // The estimate was far below 6000 tokens, so the session counts more tokens for the same text now.
      assertTrue(session.tokenFactor.toString(), session.tokenFactor > 1.0)
      // Without a cost of the service and without prices, the call has no cost.
      assertEquals(1, session.usage.requests)
      assertEquals(6000L, session.usage.input)
      assertFalse(session.usage.hasCost)
    }
    finally {
      server.stop(0)
    }
  }

  fun `test the cost of the service and the prices of the settings`() {
    var cost = true
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      exchange.requestBody.readAllBytes()
      // Like OpenRouter and NanoGPT: the usage has the cost in US dollars and the cached tokens.
      val usage = if (cost) ""","cost":0.0042,"estimated_cost":0.005""" else ""","estimated_cost":0.005"""
      val body = listOf(
        """{"choices":[{"index":0,"delta":{"content":"Hi."},"finish_reason":"stop"}]}""",
        """{"choices":[],"usage":{"prompt_tokens":10000,"completion_tokens":2000,"prompt_tokens_details":{"cached_tokens":4000},"completion_tokens_details":{"reasoning_tokens":500}$usage}}""",
      ).joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { it.write(body.toByteArray()) }
    }
    server.start()
    try {
      val endpoint = AiEndpoint(AiProvider.OPENAI_COMPATIBLE, "http://127.0.0.1:${server.address.port}/v1", "m", null, 500)
      val usage = AgentChat(endpoint).send("sys", listOf(AgentMessage(AgentRole.USER, "Say hi.")), emptyList()).usage!!
      assertEquals(dev.restudio.data.ai.agent.AgentCallUsage(10000, 2000, 4000, 500, 0.0042, 0.005), usage)

      // The prices of the settings win: 6000 input, 4000 cache read and 2000 output tokens.
      val prices = dev.restudio.data.ai.agent.AgentPrices(input = 1.0, output = 4.0, cachedInput = 0.1)
      val session = AgentSession()
      session.run(AgentSetup(AgentChat(endpoint), tools(), "sys", 5, 64_000, 500, prices), "Say hi.", object : AgentListener {})
      assertEquals((6000 * 1.0 + 4000 * 0.1 + 2000 * 4.0) / 1_000_000, session.usage.cost, 1e-9)
      assertEquals(0.0042, session.usage.serviceCost, 1e-9)
      // Without prices, the cost of the service gives it.
      session.run(AgentSetup(AgentChat(endpoint), tools(), "sys", 5, 64_000, 500), "Again.", object : AgentListener {})
      assertEquals(0.0144 + 0.0042, session.usage.cost, 1e-9)
      // Without prices and without the cost of the service, the estimate of the service gives it.
      cost = false
      session.run(AgentSetup(AgentChat(endpoint), tools(), "sys", 5, 64_000, 500), "Once more.", object : AgentListener {})
      assertEquals(3, session.usage.requests)
      assertEquals(30000L, session.usage.input)
      assertEquals(12000L, session.usage.cachedInput)
      assertEquals(1500L, session.usage.reasoning)
      assertEquals(0.0144 + 0.0042 + 0.005, session.usage.cost, 1e-9)
      assertEquals(0.0084, session.usage.serviceCost, 1e-9)
      assertEquals(0, session.usage.unpriced)
      session.clear()
      assertEquals(0, session.usage.requests)
    }
    finally {
      server.stop(0)
    }
  }

  fun `test the ledger adds the usage of each day`() {
    val folder = Files.createTempDirectory("ledger")
    try {
      val ledger = dev.restudio.data.ai.agent.AgentLedger(folder.resolve("usage.json"))
      val today = java.time.LocalDate.of(2026, 12, 22)
      val call = dev.restudio.data.ai.agent.AgentUsageTotals(1, 1000, 100, 200, 0, 0.01, 0)
      ledger.add(call, today)
      ledger.add(call, today)
      ledger.add(call, today.minusDays(1))
      ledger.add(call, java.time.LocalDate.of(2026, 11, 30))
      // A delta without calls changes nothing.
      ledger.add(dev.restudio.data.ai.agent.AgentUsageTotals(), today)
      assertEquals(2, ledger.day(today).requests)
      assertEquals(0.02, ledger.day(today).cost, 1e-9)
      assertEquals(3, ledger.month(today).requests)
      assertEquals(4, ledger.total().requests)
      assertEquals(4000L, dev.restudio.data.ai.agent.AgentLedger(folder.resolve("usage.json")).total().input)
    }
    finally {
      folder.toFile().deleteRecursively()
    }
  }

  fun `test the line counts of a changed file`() {
    val change = dev.restudio.data.ai.agent.AgentFileChange.of("src/a.kt", "one\ntwo\nthree\n", "one\nTWO\nthree\nfour\n")
    assertEquals(dev.restudio.data.ai.agent.AgentFileChange("src/a.kt", 2, 1, false), change)
    assertEquals(dev.restudio.data.ai.agent.AgentFileChange("b.kt", 2, 0, true), dev.restudio.data.ai.agent.AgentFileChange.of("b.kt", null, "x\ny"))
    assertEquals(dev.restudio.data.ai.agent.AgentFileChange("c.kt", 0, 0, false), dev.restudio.data.ai.agent.AgentFileChange.of("c.kt", "same\r\n", "same\n"))
    assertEquals("5m", dev.restudio.data.ai.agent.AgentSidebar.ago(0, 5 * 60_000))
    assertEquals("2d", dev.restudio.data.ai.agent.AgentSidebar.ago(0, 2 * 24 * 3_600_000L + 1))
  }

  fun `test the transcript follows the output only at the bottom`() {
    // At the bottom (value + visible reaches the maximum): follow.
    assertTrue(dev.restudio.data.ai.agent.atBottom(880, 120, 1000, 24))
    // Within the slack: still follow.
    assertTrue(dev.restudio.data.ai.agent.atBottom(860, 120, 1000, 24))
    // Scrolled up to read: do not follow.
    assertFalse(dev.restudio.data.ai.agent.atBottom(400, 120, 1000, 24))
    // An empty or short transcript (maximum == visible) is at the bottom.
    assertTrue(dev.restudio.data.ai.agent.atBottom(0, 120, 120, 24))
  }

  fun `test the repetition detector finds a loop`() {
    val detector = dev.restudio.data.ai.agent.RepetitionDetector()
    val line = "the same long dead-end option again and again here now\n"
    var looped = false
    repeat(120) { if (detector.accept(line)) looped = true }
    assertTrue(looped)
    // Varied long lines do not trip it.
    val varied = dev.restudio.data.ai.agent.RepetitionDetector()
    var variedLooped = false
    for (i in 0 until 400) if (varied.accept("a distinct long line number $i with enough length to count\n")) variedLooped = true
    assertFalse(variedLooped)
    // A short refrain is ignored.
    val short = dev.restudio.data.ai.agent.RepetitionDetector()
    var shortLooped = false
    repeat(400) { if (short.accept("ok\n")) shortLooped = true }
    assertFalse(shortLooped)
  }

  fun `test the penalties go into the request`() {
    val endpoint = AiEndpoint(AiProvider.OPENAI_COMPATIBLE, "http://x/v1", "m", null, 100)
    val body = AgentChat(endpoint, frequencyPenalty = 0.5, presencePenalty = 0.2).body("sys", listOf(AgentMessage(AgentRole.USER, "hi")), emptyList())
    assertEquals(0.5, body.get("frequency_penalty").asDouble)
    assertEquals(0.2, body.get("presence_penalty").asDouble)
    // Zero sends none.
    val none = AgentChat(endpoint).body("sys", listOf(AgentMessage(AgentRole.USER, "hi")), emptyList())
    assertFalse(none.has("frequency_penalty"))
    assertFalse(none.has("presence_penalty"))
  }

  fun `test send stops a repetition loop`() {
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      exchange.sendResponseHeaders(200, 0)
      runCatching {
        exchange.responseBody.use { out ->
          repeat(200) {
            out.write("data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"the same dead-end option again and again here now\\n\"}}]}\n\n".toByteArray())
            out.flush()
          }
          out.write("data: [DONE]\n\n".toByteArray())
        }
      }
    }
    server.start()
    try {
      val endpoint = AiEndpoint(AiProvider.OPENAI_COMPATIBLE, "http://127.0.0.1:${server.address.port}/v1", "m", null, 500)
      val error = try {
        AgentChat(endpoint).send("sys", listOf(AgentMessage(AgentRole.USER, "hi")), emptyList())
        null
      }
      catch (e: dev.restudio.data.ai.AiException) {
        e
      }
      assertNotNull(error)
      assertTrue(error!!.message, error.message!!.contains("repeated itself"))
    }
    finally {
      server.stop(0)
    }
  }

  fun `test a restored chat estimates its context`() {
    val session = AgentSession()
    session.restore(listOf(AgentMessage(AgentRole.USER, "x".repeat(4000)), AgentMessage(AgentRole.ASSISTANT, "y".repeat(400))))
    assertFalse(session.countedTokens)
    assertTrue(session.usedTokens.toString(), session.usedTokens in 1_000..1_200)
  }

  fun `test the usage texts and the typed prices`() {
    assertEquals("950", dev.restudio.data.ai.agent.AgentUsageTotals.tokens(950))
    assertEquals("12.4k", dev.restudio.data.ai.agent.AgentUsageTotals.tokens(12_400))
    assertEquals("1.2M", dev.restudio.data.ai.agent.AgentUsageTotals.tokens(1_234_567))
    assertEquals("$0.0042", dev.restudio.data.ai.agent.AgentUsageTotals.money(0.0042))
    assertEquals("$1.50", dev.restudio.data.ai.agent.AgentUsageTotals.money(1.5))
    assertEquals(0.06, dev.restudio.data.ai.agent.AgentPrices.parse(" 0,06 "))
    // 4000 plain input, 4000 cache read, 2000 cache write and 1000 output tokens.
    val usage = dev.restudio.data.ai.agent.AgentCallUsage(input = 10_000, output = 1_000, cachedInput = 4_000, cacheWrite = 2_000)
    assertEquals(0.0109, dev.restudio.data.ai.agent.AgentPrices(1.0, 4.0, 0.1, 1.25).cost(usage), 1e-9)
    // A cache price that is not set is the input price.
    assertEquals(0.014, dev.restudio.data.ai.agent.AgentPrices(1.0, 4.0).cost(usage), 1e-9)
    assertEquals(0.0, dev.restudio.data.ai.agent.AgentPrices.parse("abc"))
    assertEquals(0.0, dev.restudio.data.ai.agent.AgentPrices.parse("-1"))
    val start = dev.restudio.data.ai.agent.AgentUsageTotals(1, 100, 10, 0, 0, 0.5, 0)
    val end = dev.restudio.data.ai.agent.AgentUsageTotals(3, 400, 30, 50, 5, 0.75, 1, 20, 0.5)
    assertEquals(dev.restudio.data.ai.agent.AgentUsageTotals(2, 300, 20, 50, 5, 0.25, 1, 20, 0.5), end.minus(start))
  }

  private fun readRequest(socket: java.net.Socket) {
    val input = socket.getInputStream()
    val header = StringBuilder()
    while (true) {
      val b = input.read()
      if (b == -1) return
      header.append(b.toChar())
      if (header.endsWith("\r\n\r\n")) break
    }
    val length = Regex("(?i)content-length:\\s*(\\d+)").find(header)?.groupValues?.get(1)?.toInt() ?: 0
    var read = 0
    val buffer = ByteArray(4096)
    while (read < length) {
      val n = input.read(buffer, 0, minOf(buffer.size, length - read))
      if (n == -1) break
      read += n
    }
  }

  fun `test a model call retries after the connection closes`() {
    val attempts = java.util.concurrent.atomic.AtomicInteger(0)
    val server = java.net.ServerSocket(0, 0, java.net.InetAddress.getLoopbackAddress())
    Thread {
      while (!server.isClosed) {
        val socket = try { server.accept() } catch (e: Exception) { break }
        try {
          readRequest(socket)
          // The first connection closes before any answer. A retry must open a new one.
          if (attempts.incrementAndGet() == 1) {
            socket.close()
          }
          else {
            val payload = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Recovered.\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n".toByteArray()
            val head = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\nContent-Length: ${payload.size}\r\n\r\n"
            socket.getOutputStream().apply { write(head.toByteArray()); write(payload); flush() }
            socket.close()
          }
        }
        catch (e: Exception) {
          runCatching { socket.close() }
        }
      }
    }.apply { isDaemon = true; start() }
    try {
      val http = java.net.http.HttpClient.newBuilder().version(java.net.http.HttpClient.Version.HTTP_1_1)
        .connectTimeout(java.time.Duration.ofSeconds(5)).build()
      val endpoint = AiEndpoint(AiProvider.OPENAI_COMPATIBLE, "http://127.0.0.1:${server.localPort}/v1", "m", null, 500)
      val reply = AgentChat(endpoint, http).send("sys", listOf(AgentMessage(AgentRole.USER, "hi")), emptyList())
      assertEquals("Recovered.", reply.text)
      assertEquals(2, attempts.get())
    }
    finally {
      server.close()
    }
  }

  fun `test the Anthropic token counts are read`() {
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/messages") { exchange ->
      exchange.requestBody.readAllBytes()
      val body = listOf(
        """{"type":"message_start","message":{"usage":{"input_tokens":50,"cache_read_input_tokens":200,"cache_creation_input_tokens":30,"output_tokens":1}}}""",
        """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hi."}}""",
        """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":7}}""",
        """{"type":"message_stop"}""",
      ).joinToString("") { "event: x\ndata: $it\n\n" }
      exchange.sendResponseHeaders(200, 0)
      exchange.responseBody.use { it.write(body.toByteArray()) }
    }
    server.start()
    try {
      val reply = AgentChat(AiEndpoint(AiProvider.ANTHROPIC, "http://127.0.0.1:${server.address.port}", "m", "k", 500))
        .send("sys", listOf(AgentMessage(AgentRole.USER, "Say hi.")), emptyList())
      assertEquals("Hi.", reply.text)
      assertEquals(280, reply.promptTokens)
      assertEquals(7, reply.outputTokens)
      assertEquals(dev.restudio.data.ai.agent.AgentCallUsage(280, 7, 200, cacheWrite = 30), reply.usage)
    }
    finally {
      server.stop(0)
    }
  }

  fun `test find_symbol gives the declarations of the index`() {
    val symbols = object : AgentHost by host {
      override fun findSymbols(query: String) = listOf(
        dev.restudio.data.ai.agent.AgentSymbol("UserService", "class", root.resolve("src/UserService.kt"), 3, "com.example"),
        dev.restudio.data.ai.agent.AgentSymbol("findById", "symbol", root.resolve("src/UserService.kt"), 9, ""),
      )
    }
    val result = AgentTools(root, symbols).call(AgentToolCall("1", "find_symbol", """{"name":"UserService"}"""))
    assertEquals("src/UserService.kt:3: class UserService (com.example)\nsrc/UserService.kt:9: symbol findById", result.text)
    assertTrue(AgentTools(root, host).call(AgentToolCall("2", "find_symbol", """{"name":"X"}""")).isError)
    assertEquals(listOf("findById"), dev.restudio.data.ai.agent.AgentSymbols.matchingNames(listOf("findById", "findByIdOrNull", "FINDBYID"), "findById"))
    assertEquals(listOf("FINDBYID", "findById", "findByIdOrNull"), dev.restudio.data.ai.agent.AgentSymbols.matchingNames(listOf("findByIdOrNull", "findById", "FINDBYID", "other"), "findbyid"))
  }

  fun `test find_usages gives the declarations and the places`() {
    val usages = object : AgentHost by host {
      override fun findUsages(query: String) = dev.restudio.data.ai.agent.AgentUsages(
        listOf(dev.restudio.data.ai.agent.AgentSymbol("findById", "symbol", root.resolve("src/Repo.kt"), 4, "Repo")),
        listOf(dev.restudio.data.ai.agent.AgentUsage(root.resolve("src/Service.kt"), 12, "val user = repo.findById(id)")),
        more = true,
      )
    }
    val result = AgentTools(root, usages).call(AgentToolCall("1", "find_usages", """{"name":"findById"}"""))
    assertEquals("Declarations:\nsrc/Repo.kt:4: symbol findById (Repo)\nUsages (1):\nsrc/Service.kt:12: val user = repo.findById(id)\n" +
                 "[More usages. The list stops at ${dev.restudio.data.ai.agent.AgentSymbols.MAX_USAGES}.]", result.text)
    val none = object : AgentHost by host {
      override fun findUsages(query: String) = dev.restudio.data.ai.agent.AgentUsages(emptyList(), emptyList(), false)
    }
    assertEquals("No declaration with the name x. Try search.", AgentTools(root, none).call(AgentToolCall("2", "find_usages", """{"name":"x"}""")).text)
  }

  fun `test the fix task names the file, the line and the errors`() {
    assertEquals("Fix the error in Main.kt at line 7:\n- Unresolved reference: foo\n- Missing ')'\nRead the file first. Change only what the fix needs.",
                 dev.restudio.data.ai.agent.AgentFixIntention.task("Main.kt", 7, listOf("Unresolved reference: foo", "Missing ')'")))
  }

  fun `test the images go into the request`() {
    val image = dev.restudio.data.ai.agent.AgentImage("image/png", "iVBORw0KGgo=")
    val messages = listOf(AgentMessage(AgentRole.USER, "What is on the screen?", images = listOf(image)))
    val openAi = AgentChat(AiEndpoint(AiProvider.OPENAI_COMPATIBLE, "http://localhost/v1", "m", null, 100)).body("sys", messages, emptyList())
    val content = openAi.getAsJsonArray("messages")[1].asJsonObject.getAsJsonArray("content")
    assertEquals("What is on the screen?", content[0].asJsonObject.get("text").asString)
    assertEquals("data:image/png;base64,iVBORw0KGgo=", content[1].asJsonObject.getAsJsonObject("image_url").get("url").asString)

    val anthropic = AgentChat(AiEndpoint(AiProvider.ANTHROPIC, "http://localhost", "m", "k", 100)).body("sys", messages, emptyList())
    val blocks = anthropic.getAsJsonArray("messages")[0].asJsonObject.getAsJsonArray("content")
    assertEquals("image", blocks[0].asJsonObject.get("type").asString)
    assertEquals("iVBORw0KGgo=", blocks[0].asJsonObject.getAsJsonObject("source").get("data").asString)
    assertEquals("What is on the screen?", blocks[1].asJsonObject.get("text").asString)

    // A message without images keeps the plain text content.
    val plain = AgentChat(AiEndpoint(AiProvider.OPENAI_COMPATIBLE, "http://localhost/v1", "m", null, 100)).body("sys", listOf(AgentMessage(AgentRole.USER, "Hi")), emptyList())
    assertEquals("Hi", plain.getAsJsonArray("messages")[1].asJsonObject.get("content").asString)
  }

  fun `test an attached image goes into the message as an image`() {
    val png = root.resolve("screen.png")
    Files.write(png, byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))
    val text = root.resolve("notes.txt")
    Files.writeString(text, "note")
    val message = AgentAttachments.message("Look at it.", listOf(png, text))
    assertTrue(message, message.contains("Attached image ${png.toAbsolutePath().normalize()}. The image is in this message."))
    assertTrue(message, message.contains("```\nnote\n```"))
    val images = AgentAttachments.images(listOf(png, text))
    assertEquals(listOf(dev.restudio.data.ai.agent.AgentImage("image/png", "iVBORw0KGgo=")), images)
    assertEquals(AgentSession.IMAGE_TOKENS + AgentSession.estimate("x") + 4, AgentSession.estimate(AgentMessage(AgentRole.USER, "x", images = images)))
  }

  fun `test rename_symbol checks the new name and needs the IDE`() {
    var asked: Triple<String, java.nio.file.Path?, String>? = null
    val ide = object : AgentHost by host {
      override fun rename(name: String, file: java.nio.file.Path?, newName: String): String {
        asked = Triple(name, file, newName)
        return "Renamed $name to $newName in 2 files"
      }
    }
    assertEquals("Renamed findById to findUser in 2 files", AgentTools(root, ide).call(AgentToolCall("1", "rename_symbol", """{"name":"findById","new_name":"findUser","path":"src/Repo.kt"}""")).text)
    assertEquals(Triple("findById", root.resolve("src/Repo.kt").toAbsolutePath().normalize(), "findUser"), asked)
    assertTrue(AgentTools(root, ide).call(AgentToolCall("2", "rename_symbol", """{"name":"a","new_name":"two words"}""")).isError)
    assertTrue(AgentTools(root, host).call(AgentToolCall("3", "rename_symbol", """{"name":"a","new_name":"b"}""")).isError)
    // The plan mode does not rename.
    assertTrue(AgentTools(root, ide, readOnly = { true }).definitions().none { it.name == "rename_symbol" })
  }
}
