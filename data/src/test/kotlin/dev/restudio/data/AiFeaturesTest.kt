package dev.restudio.data

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.xmlb.XmlSerializer
import com.sun.net.httpserver.HttpServer
import dev.restudio.data.ai.AiAccess
import dev.restudio.data.ai.AiClient
import dev.restudio.data.ai.AiCompletionClient
import dev.restudio.data.ai.AiCompletionContext
import dev.restudio.data.ai.AiCompletionText
import dev.restudio.data.ai.AiEndpoint
import dev.restudio.data.ai.AiException
import dev.restudio.data.ai.AiPrompts
import dev.restudio.data.ai.AiProvider
import dev.restudio.data.ai.AiRequest
import dev.restudio.data.ai.AiSettings
import dev.restudio.data.ai.AiText
import dev.restudio.data.ai.SchemaContext
import dev.restudio.data.ai.SchemaContextReader
import dev.restudio.data.ai.effectiveAiAccess
import dev.restudio.data.ai.mcp.McpServer
import dev.restudio.data.ai.mcp.McpService
import dev.restudio.data.api.CompletionModel
import dev.restudio.data.api.QueryResult
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.ConnectionType
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataKind
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files

/** The AI features without a real AI service: the prompts, the access levels, the HTTP client and the MCP server. */
class AiFeaturesTest : BasePlatformTestCase() {
  private val secretValue = "ROW-VALUE-7731"

  private fun context(access: AiAccess, hidden: Set<String> = emptySet()) = SchemaContext(
    DataKind.POSTGRESQL, access,
    tables = listOf(CompletionModel.TableInfo("shop", "orders", listOf("id", "customer_email", "total"))),
    foreignKeys = listOf(CompletionModel.ForeignKey("shop", "orders", listOf("customer_id"), "shop", "customers", listOf("id"))),
    samples = mapOf("shop.orders" to QueryResult.Table(listOf("id", "customer_email"), listOf(listOf("1", secretValue)), false, 0)),
    hidden = hidden,
  )

  fun `test each access level shows only its facts`() {
    for (access in AiAccess.entries.filter { it != AiAccess.DEFAULT }) {
      val prompt = AiPrompts.generateQuery(context(access), "sql", "the largest orders")
      val text = prompt.system + prompt.user
      assertEquals(access.toString(), access == AiAccess.SAMPLE_ROWS, text.contains(secretValue))
      assertEquals(access.toString(), access.allows(AiAccess.COLUMNS), text.contains("customer_email"))
      assertEquals(access.toString(), access.allows(AiAccess.NAMES), text.contains("shop.orders"))
      assertTrue(text.contains("the largest orders"))
    }
    // The explanations obey the levels too.
    val explain = AiPrompts.explainError(context(AiAccess.COLUMNS), "sql", "SELECT x FROM orders", "column x does not exist")
    assertFalse(explain.system.contains(secretValue))
    assertTrue(explain.user.contains("column x does not exist"))
  }

  fun `test all environments show sample rows by default, and the choice of the user stays`() {
    val config = ConnectionConfig()
    for (type in ConnectionType.entries) {
      config.connectionType = type
      config.aiAccess = AiAccess.DEFAULT
      assertEquals(type.toString(), AiAccess.SAMPLE_ROWS, config.effectiveAiAccess)
      config.aiAccess = AiAccess.NONE
      assertEquals(type.toString(), AiAccess.NONE, config.effectiveAiAccess)
    }
    config.aiAccess = AiAccess.SAMPLE_ROWS
    config.aiSampleRows = 3
    val back = XmlSerializer.deserialize(XmlSerializer.serialize(config), ConnectionConfig::class.java)
    for (copy in listOf(back, config.copy())) {
      assertEquals(AiAccess.SAMPLE_ROWS, copy.aiAccess)
      assertEquals(3, copy.aiSampleRows)
    }
  }

  fun `test the prompts never contain the host, the user or the password`() {
    val config = ConnectionConfig().apply {
      kind = DataKind.POSTGRESQL; host = "db1.secret-host.example:5433,db2.secret-host.example"; user = "alice_admin"
      sshEnabled = true; sshHost = "bastion.secret-host.example"; sshUser = "tunnel_user"
    }
    val hidden = SchemaContextReader.hiddenTexts(config, "pa55-word")
    val error = "FATAL: password authentication failed for user \"alice_admin\" at db1.secret-host.example (password pa55-word) via bastion.secret-host.example"
    for (access in AiAccess.entries) {
      val requests = listOf(
        AiPrompts.explainError(context(access, hidden), "sql", "SELECT 1 -- tunnel_user", error),
        AiPrompts.generateQuery(context(access, hidden), "sql", "orders of alice_admin"),
        AiPrompts.explainQuery(context(access, hidden), "sql", "SELECT 'pa55-word'"),
      )
      for (request in requests) {
        val text = request.system + request.user
        for (secret in listOf("secret-host", "alice_admin", "pa55-word", "tunnel_user")) assertFalse("$secret in $text", text.contains(secret))
      }
    }
  }

  fun `test the reader takes sample rows only at the sample level`() {
    val file = Files.createTempFile("restudio-ai", ".db")
    val config = ConnectionConfig().apply { name = "ai"; kind = DataKind.SQLITE; this.file = file.toString() }
    config.kind.adapter().connect(config, null).use { session ->
      session.execute("CREATE TABLE orders (id INTEGER PRIMARY KEY, email TEXT)")
      for (i in 1..10) session.execute("INSERT INTO orders (email) VALUES ('user$i@$secretValue')")
      for (access in listOf(AiAccess.NONE, AiAccess.NAMES, AiAccess.COLUMNS, AiAccess.SAMPLE_ROWS)) {
        config.aiAccess = access
        config.aiSampleRows = 2
        val context = SchemaContextReader.read(config, session, null)
        val text = AiPrompts.schemaText(context)
        assertEquals(access.toString(), access == AiAccess.SAMPLE_ROWS, text.contains(secretValue))
        assertEquals(access.toString(), access.allows(AiAccess.NAMES), text.contains("orders"))
        assertEquals(access.toString(), access.allows(AiAccess.COLUMNS), text.contains("email"))
        assertFalse(text.contains(file.toString()))
        if (access == AiAccess.SAMPLE_ROWS) assertEquals(2, context.samples.values.single().rows.size)
      }
    }
    Files.deleteIfExists(file)
  }

  fun `test the completion text fits at the caret`() {
    assertEquals("a + b", AiCompletionText.clean("a + b<|endoftext|>junk", ""))
    // A blank line ends the completion, and the rest of the line is not written two times.
    assertEquals("total(items)", AiCompletionText.clean("total(items))\n\nfun other() {}", ")"))
    assertEquals("\n  return x\n}", AiCompletionText.clean("\n  return x\n}\n\n\nclass B", ""))
    assertEquals("", AiCompletionText.clean("   \n", ""))
    assertEquals(AiCompletionText.MAX_LINES, AiCompletionText.clean((1..30).joinToString("\n") { "line $it" }, "").lines().size)
    assertEquals("x", AiCompletionText.clean("<fim_middle>x<|file_sep|>other file", ""))
    // A real model wrote the space before the caret and the closing brace after it again.
    assertEquals("number % 2 == 0", AiCompletionText.clean("    number % 2 == 0\n}", "\n}\n", "fun isEven(number: Int): Boolean {\n  return "))
    assertEquals(" + b", AiCompletionText.clean(" + b", "", "val c = a"))
    // A complete inner block keeps its closing brace.
    assertEquals("if (x) {\n    y()\n  }", AiCompletionText.clean("if (x) {\n    y()\n  }", "\n}\n", "  "))
    assertEquals("a()\n  b()", AiCompletionText.clean("a()\n  b()\n}\n", "\n}\nfun next() {}\n", "  "))
  }

  fun `test the completion context keeps whole lines`() {
    val text = "a".repeat(AiCompletionClient.MAX_PREFIX) + "\nfun f() {\n  val x = |\n}\n" + "b".repeat(AiCompletionClient.MAX_SUFFIX) + "\nend"
    val offset = text.indexOf('|')
    val context = AiCompletionClient.context(text, offset)
    assertEquals("fun f() {\n  val x = ", context.prefix)
    assertEquals("|\n}", context.suffix)
    assertFalse(context.suffix.endsWith("end"))
    assertEquals(AiCompletionContext("ab", "cd"), AiCompletionClient.context("abcd", 2))
  }

  fun `test the completion finds the API of the server`() {
    val infill = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
    val completions = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
    fun serve(withInfill: Boolean): HttpServer {
      val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
      server.createContext("/") { exchange ->
        val body = JsonParser.parseString(exchange.requestBody.readAllBytes().decodeToString()).asJsonObject
        val (status, answer) = when {
          exchange.requestURI.path == "/infill" && withInfill -> { infill.add(body); 200 to """{"content":"a + b\n\nmore"}""" }
          exchange.requestURI.path == "/v1/completions" -> { completions.add(body); 200 to """{"choices":[{"text":"a - b"}]}""" }
          else -> 404 to "not found"
        }
        exchange.sendResponseHeaders(status, 0)
        exchange.responseBody.use { it.write(answer.toByteArray()) }
      }
      server.start()
      return server
    }
    val llama = serve(true)
    val ollama = serve(false)
    try {
      val context = AiCompletionContext("return ", "\n")
      assertEquals("a + b", AiCompletionClient("http://127.0.0.1:${llama.address.port}/v1", "m").complete(context).get())
      assertEquals("return ", infill.single().get("input_prefix").asString)
      assertEquals(AiCompletionClient.MAX_TOKENS, infill.single().get("n_predict").asInt)
      // A server without /infill gets the request of the OpenAI completions API, with the suffix.
      val client = AiCompletionClient("http://127.0.0.1:${ollama.address.port}/v1", "qwen2.5-coder:1.5b")
      assertEquals("a - b", client.complete(context).get())
      assertEquals("a - b", client.complete(context).get())
      assertEquals(2, completions.size)
      assertEquals("qwen2.5-coder:1.5b", completions[0].get("model").asString)
      assertEquals("\n", completions[0].get("suffix").asString)
      assertEquals(1, infill.size)
    }
    finally {
      llama.stop(0)
      ollama.stop(0)
      AiCompletionClient.reset()
    }
  }

  fun `test the completion setting needs a server`() {
    AiSettings.completionEnabled = true
    try {
      AiSettings.provider = AiProvider.ANTHROPIC
      assertFalse(AiSettings.completionAvailable)
      AiSettings.completionBaseUrl = "http://localhost:8012"
      assertTrue(AiSettings.completionAvailable)
      AiSettings.completionBaseUrl = ""
      AiSettings.provider = AiProvider.OPENAI_COMPATIBLE
      assertTrue(AiSettings.completionAvailable)
    }
    finally {
      AiSettings.completionEnabled = false
      AiSettings.provider = AiProvider.OFF
    }
  }

  fun `test the answer text`() {
    assertEquals("SELECT 1;", AiText.code("Here it is:\n```sql\nSELECT 1;\n```\nDone."))
    assertEquals("SELECT 2", AiText.code("SELECT 2"))
    assertEquals("top 5 customers", AiText.question("  -- ai: top 5 customers"))
    assertEquals("keys of user 1", AiText.question("# AI: keys of user 1"))
    assertNull(AiText.question("-- a comment"))
    assertNull(AiText.question("-- ai:"))
    val plain = AiText.plain("## Cause\nThe **column** `x` is *missing*.\n* one\n```sql\nSELECT 1\n```\n[docs](https://example.com)")
    assertEquals("Cause\nThe column x is missing.\n- one\n    SELECT 1\ndocs (https://example.com)", plain)
  }

  /** A local HTTP server that records the request and answers with [status] and [body]. */
  private class MockService(status: Int, body: String, contentType: String = "text/event-stream") : AutoCloseable {
    var headers: Map<String, String> = emptyMap()
    var requestBody: JsonObject? = null
    var path: String? = null
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
      createContext("/") { exchange ->
        path = exchange.requestURI.path
        headers = exchange.requestHeaders.mapKeys { it.key.lowercase() }.mapValues { it.value.first() }
        requestBody = JsonParser.parseString(exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)).asJsonObject
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", contentType)
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
      }
      start()
    }
    val url = "http://127.0.0.1:${server.address.port}"

    override fun close() = server.stop(0)
  }

  private fun aiError(block: () -> Unit): AiException {
    val error = runCatching(block).exceptionOrNull()
    assertTrue("$error", error is AiException)
    return error as AiException
  }

  private val request = AiRequest("You write SQL.", "the largest orders")

  fun `test the Anthropic request and the streamed answer`() {
    val events = listOf(
      """{"type":"message_start","message":{"id":"msg_1","type":"message"}}""",
      """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
      """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"```sql\nSELECT"}}""",
      """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":" 1\n```"}}""",
      """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":5}}""",
      """{"type":"message_stop"}""",
    ).joinToString("") { "event: x\ndata: $it\n\n" }
    MockService(200, events).use { mock ->
      val client = AiClient(AiEndpoint(AiProvider.ANTHROPIC, mock.url, "claude-opus-5-5", "sk-test-key", 4000))
      val parts = mutableListOf<String>()
      val answer = client.complete(request) { parts += it }
      assertEquals("```sql\nSELECT 1\n```", answer)
      assertEquals(2, parts.size)
      assertEquals("/v1/messages", mock.path)
      assertEquals("sk-test-key", mock.headers["x-api-key"])
      assertEquals(AiClient.ANTHROPIC_VERSION, mock.headers["anthropic-version"])
      assertNull(mock.headers["authorization"])
      val body = mock.requestBody!!
      assertEquals("claude-opus-5-5", body.get("model").asString)
      assertEquals(4000, body.get("max_tokens").asInt)
      assertTrue(body.get("stream").asBoolean)
      assertEquals("You write SQL.", body.get("system").asString)
      val messages = body.getAsJsonArray("messages")
      assertEquals(1, messages.size())
      assertEquals("user", messages[0].asJsonObject.get("role").asString)
      assertEquals("the largest orders", messages[0].asJsonObject.get("content").asString)
      // A base URL other than the Anthropic API does not get the beta fallbacks.
      assertNull(body.get("fallbacks"))
      assertNull(mock.headers["anthropic-beta"])
    }
    // The real API with a current model gets the fallbacks.
    val real = AiClient(AiEndpoint(AiProvider.ANTHROPIC, AiProvider.ANTHROPIC.defaultBaseUrl, "claude-opus-5-5", "k", 100))
    assertEquals("default", real.body(request).get("fallbacks").asString)
    assertEquals(AiClient.FALLBACK_BETA, real.httpRequest(request).headers().firstValue("anthropic-beta").orElse(null))
  }

  fun `test the OpenAI-compatible request and the streamed answer`() {
    val events = listOf(
      """{"choices":[{"index":0,"delta":{"role":"assistant","content":"SELECT"}}]}""",
      """{"choices":[{"index":0,"delta":{"content":" 2"}}]}""",
      """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
    ).joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"
    MockService(200, events).use { mock ->
      val answer = AiClient(AiEndpoint(AiProvider.OPENAI_COMPATIBLE, mock.url + "/v1/", "llama3.1", "local-key", 500)).complete(request)
      assertEquals("SELECT 2", answer)
      assertEquals("/v1/chat/completions", mock.path)
      assertEquals("Bearer local-key", mock.headers["authorization"])
      assertNull(mock.headers["x-api-key"])
      val body = mock.requestBody!!
      assertEquals("llama3.1", body.get("model").asString)
      assertEquals(500, body.get("max_tokens").asInt)
      val messages = body.getAsJsonArray("messages")
      assertEquals("system", messages[0].asJsonObject.get("role").asString)
      assertEquals("You write SQL.", messages[0].asJsonObject.get("content").asString)
      assertEquals("user", messages[1].asJsonObject.get("role").asString)
    }
    // A local model without a key gets no authorization header.
    MockService(200, "data: [DONE]\n\n").use { mock ->
      assertEquals("", AiClient(AiEndpoint(AiProvider.OPENAI_COMPATIBLE, mock.url, "m", null, 500)).complete(request))
      assertNull(mock.headers["authorization"])
    }
  }

  fun `test the commit message prompt and answer`() {
    val request = AiPrompts.commitMessage("Index: A.kt\n+new\n", listOf("data: add the agent", "fork: bump"), "fix the login")
    assertTrue(request.system, "imperative" in request.system)
    assertTrue(request.system, "- data: add the agent\n- fork: bump" in request.system)
    assertTrue(request.user, "fix the login" in request.user && "```diff\nIndex: A.kt\n+new\n```" in request.user)
    // No history and no hint: the prompt has no empty parts.
    val plain = AiPrompts.commitMessage("+x", emptyList(), " ")
    assertFalse("last commit subjects" in plain.system)
    assertTrue(plain.user.startsWith("The change:"))

    assertEquals("Add the login", AiText.commitMessage("<think>The diff adds a login.</think>\n\nAdd the login"))
    assertEquals("", AiText.commitMessage("<think>Still thinking"))
    assertEquals("Add the login\n\nThe users need it.", AiText.commitMessage("```text\nAdd the login\n\nThe users need it.\n```"))
    assertEquals("Add the", AiText.commitMessage("```\nAdd the"))
  }

  fun `test a long diff keeps a part of each file`() {
    val small = "Index: small.txt\n-a\n+b\n"
    val large = "Index: large.txt\n" + (1..500).joinToString("") { "+line $it\n" }
    val diff = large + small
    val cut = dev.restudio.data.ai.VcsChanges.limit(diff, 1_000)
    assertTrue(cut.length.toString(), cut.length <= 1_100)
    assertTrue(cut, cut.endsWith(small))
    assertTrue(cut, "Index: large.txt\n+line 1\n" in cut)
    assertTrue(cut, Regex("""\[\d+ more lines of this file are cut.]""").containsMatchIn(cut))
    assertEquals(small, dev.restudio.data.ai.VcsChanges.limit(small, 1_000))
    val ide = "Index: a.txt\nIDEA additional info:\nSubsystem: com.intellij.openapi.diff.impl.patch.CharsetEP\n<+>UTF-8\n===\n--- a/a.txt\n+++ b/a.txt\n-<+>x\n"
    assertEquals("Index: a.txt\n===\n--- a/a.txt\n+++ b/a.txt\n-<+>x\n", dev.restudio.data.ai.VcsChanges.clean(ide))
  }

  fun `test the errors of the service`() {
    MockService(401, """{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key"}}""", "application/json").use { mock ->
      val e = aiError {
        AiClient(AiEndpoint(AiProvider.ANTHROPIC, mock.url, "claude-opus-5-5", "sk-very-secret", 100)).complete(request)
      }
      assertTrue(e.message, e.message!!.contains("401") && e.message!!.contains("invalid x-api-key"))
      assertFalse(e.message!!.contains("sk-very-secret"))
    }
    val refusal = """data: {"type":"message_delta","delta":{"stop_reason":"refusal"}}""" + "\n\n" + """data: {"type":"message_stop"}""" + "\n\n"
    MockService(200, refusal).use { mock ->
      aiError { AiClient(AiEndpoint(AiProvider.ANTHROPIC, mock.url, "m", "k", 100)).complete(request) }
    }
    val streamError = """data: {"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}""" + "\n\n"
    MockService(200, streamError).use { mock ->
      val e = aiError { AiClient(AiEndpoint(AiProvider.ANTHROPIC, mock.url, "m", "k", 100)).complete(request) }
      assertEquals("Overloaded", e.message)
    }
    MockService(500, """{"error":"model not found"}""", "application/json").use { mock ->
      val e = aiError { AiClient(AiEndpoint(AiProvider.OPENAI_COMPATIBLE, mock.url, "m", null, 100)).complete(request) }
      assertTrue(e.message, e.message!!.contains("model not found"))
    }
  }

  fun `test the environment guess from the name and the host`() {
    fun guess(name: String = "", host: String = "", url: String = "") =
      ConnectionType.guess(ConnectionConfig().also { it.name = name; it.host = host; it.url = url })
    assertEquals(ConnectionType.PROD, guess(name = "orders-prod"))
    assertEquals(ConnectionType.PROD, guess(host = "db.prd2.example.com"))
    assertEquals(ConnectionType.PROD, guess(url = "jdbc:postgresql://live-db:5432/shop"))
    assertEquals(ConnectionType.STAGING, guess(name = "Shop (staging)"))
    assertEquals(ConnectionType.TEST, guess(host = "qa.internal"))
    assertEquals(ConnectionType.DEV, guess(host = "localhost"))
    assertEquals(ConnectionType.DEV, guess(host = "127.0.0.1"))
    // A production word wins, and a word inside another word does not count.
    assertEquals(ConnectionType.PROD, guess(name = "dev copy of prod"))
    assertNull(guess(name = "product catalog", host = "devops-tools"))
    assertNull(guess(name = "shop"))
  }

  fun `test the MCP server with a SQLite connection`() {
    val file = Files.createTempFile("restudio-mcp", ".db")
    val shop = ConnectionConfig().apply {
      name = "mcp shop"; kind = DataKind.SQLITE; this.file = file.toString(); aiAccess = AiAccess.SAMPLE_ROWS
    }
    val prod = ConnectionConfig().apply { name = "mcp prod"; kind = DataKind.SQLITE; this.file = file.toString(); connectionType = ConnectionType.PROD; confirmWrites = true }
    val hidden = ConnectionConfig().apply { name = "mcp hidden"; kind = DataKind.SQLITE; this.file = file.toString(); aiAccess = AiAccess.NONE }
    val twins = listOf(ConnectionType.DEV, ConnectionType.STAGING).map { type ->
      ConnectionConfig().apply { name = "mcp twin"; kind = DataKind.SQLITE; this.file = file.toString(); connectionType = type }
    }
    val names = ConnectionConfig().apply { name = "mcp names"; kind = DataKind.SQLITE; this.file = file.toString(); aiAccess = AiAccess.NAMES }
    val all = listOf(shop, prod, names, hidden) + twins
    all.forEach { DataConnections.getInstance().save(it) }
    shop.kind.adapter().connect(shop, null).use { session ->
      session.execute("CREATE TABLE orders (id INTEGER PRIMARY KEY, customer TEXT, total REAL)")
      for (i in 1..5) session.execute("INSERT INTO orders (customer, total) VALUES ('c$i', $i)")
    }
    val writes = AiSettings.mcpAllowWrites
    val server = McpServer(McpService.newTools(), "test-token", 0)
    try {
      val http = HttpClient.newHttpClient()
      fun post(body: String, token: String? = "test-token"): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI.create(server.url)).header("Content-Type", "application/json")
          .header("Accept", "application/json, text/event-stream").POST(HttpRequest.BodyPublishers.ofString(body))
        token?.let { builder.header("Authorization", "Bearer $it") }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
      }
      var id = 0
      fun rpc(method: String, params: String = "{}"): JsonObject {
        val response = post("""{"jsonrpc":"2.0","id":${++id},"method":"$method","params":$params}""")
        assertEquals(response.body(), 200, response.statusCode())
        return JsonParser.parseString(response.body()).asJsonObject
      }
      fun tool(name: String, arguments: String): Pair<String, Boolean> {
        val result = rpc("tools/call", """{"name":"$name","arguments":$arguments}""").getAsJsonObject("result")
        return result.getAsJsonArray("content")[0].asJsonObject.get("text").asString to result.get("isError").asBoolean
      }

      assertEquals(401, post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""", token = null).statusCode())
      assertEquals(401, post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""", token = "wrong").statusCode())

      val init = rpc("initialize", """{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"test","version":"1"}}""")
      assertEquals("2025-06-18", init.getAsJsonObject("result").get("protocolVersion").asString)
      assertEquals("restudio-data", init.getAsJsonObject("result").getAsJsonObject("serverInfo").get("name").asString)
      assertEquals(202, post("""{"jsonrpc":"2.0","method":"notifications/initialized"}""").statusCode())

      val tools = rpc("tools/list").getAsJsonObject("result").getAsJsonArray("tools").map { it.asJsonObject.get("name").asString }
      assertEquals(listOf("list_connections", "list_objects", "describe_table", "run_query", "read_key", "list_log_streams", "list_log_fields",
                          "search_logs", "log_histogram", "log_field_values", "log_context", "redis_scan_keys", "redis_read_key",
                          "kafka_topics", "kafka_consume", "kafka_groups", "kafka_group", "es_indices", "es_mapping", "graylog_dashboards", "graylog_dashboard", "rabbitmq_queues", "rabbitmq_peek", "rabbitmq_overview", "rabbitmq_queue", "rabbitmq_exchanges", "rabbitmq_connections", "grafana_datasources", "grafana_metrics", "grafana_query", "grafana_dashboards", "grafana_dashboard", "grafana_alerts", "grafana_annotations", "k8s_contexts", "k8s_pods", "k8s_pod_logs", "k8s_resources", "k8s_get", "k8s_describe", "k8s_events", "k8s_rollout", "k8s_top", "gitlab_merge_requests",
                          "gitlab_merge_request", "gitlab_pipelines", "gitlab_pipeline_jobs", "gitlab_job_log"), tools)

      val (connections, _) = tool("list_connections", "{}")
      assertTrue(connections, connections.contains("mcp shop"))
      assertTrue(connections, connections.contains("mcp names"))
      assertFalse(connections, connections.contains("mcp hidden"))
      val list = JsonParser.parseString(connections).asJsonObject
      assertEquals(1, list.get("hidden").asInt)
      val environments = list.getAsJsonArray("connections").map { it.asJsonObject }.associate { it.get("id").asString to it.get("environment").asString }
      assertEquals(listOf("unknown", "prod", "dev", "staging"), listOf(shop, prod, twins[0], twins[1]).map { environments[it.id] })
      val (onlyProd, _) = tool("list_connections", """{"environment":"prod"}""")
      assertEquals(listOf(prod.id), JsonParser.parseString(onlyProd).asJsonObject.getAsJsonArray("connections").map { it.asJsonObject.get("id").asString })
      assertTrue(tool("list_connections", """{"environment":"moon"}""").second)

      // A name in two environments needs the id.
      val (twin, twinError) = tool("run_query", """{"connection":"mcp twin","sql":"SELECT 1"}""")
      assertTrue(twin, twinError)
      assertTrue(twin, twins.all { it.id in twin } && "staging" in twin)
      assertFalse(tool("run_query", """{"connection":"${twins[1].id}","sql":"SELECT 1"}""").second)
      assertFalse(connections, connections.contains(file.toString()))

      val (rows, rowsError) = tool("run_query", """{"connection":"mcp shop","sql":"SELECT customer FROM orders ORDER BY id","limit":3}""")
      assertFalse(rows, rowsError)
      val table = JsonParser.parseString(rows).asJsonObject
      assertEquals(listOf("c1", "c2", "c3"), table.getAsJsonArray("rows").map { it.asJsonArray[0].asString })
      assertTrue(table.get("truncated").asBoolean)

      val (describe, _) = tool("describe_table", """{"connection":"${shop.id}","table":"orders"}""")
      assertTrue(describe, describe.contains("customer"))
      val (objects, objectsError) = tool("list_objects", """{"connection":"mcp names","path":[]}""")
      assertFalse(objects, objectsError)

      // The names level gives no columns and no rows.
      assertTrue(tool("describe_table", """{"connection":"mcp names","table":"orders"}""").second)
      assertTrue(tool("run_query", """{"connection":"mcp names","sql":"SELECT * FROM orders"}""").second)
      assertTrue(tool("run_query", """{"connection":"${hidden.id}","sql":"SELECT * FROM orders"}""").second)
      // A production connection gives rows by default.
      assertFalse(tool("run_query", """{"connection":"mcp prod","sql":"SELECT * FROM orders"}""").second)

      // A write is refused by default.
      AiSettings.mcpAllowWrites = false
      val (refused, refusedError) = tool("run_query", """{"connection":"mcp shop","sql":"DELETE FROM orders"}""")
      assertTrue(refused, refusedError)
      assertTrue(refused, refused.contains("Writes from MCP are off"))
      assertEquals("5", JsonParser.parseString(tool("run_query", """{"connection":"mcp shop","sql":"SELECT COUNT(*) FROM orders"}""").first)
        .asJsonObject.getAsJsonArray("rows")[0].asJsonArray[0].asString)

      // With the setting, a connection without write rules takes the write. A connection that confirms writes refuses it.
      AiSettings.mcpAllowWrites = true
      // A connection without an environment can be a production database, so the MCP server does not write to it.
      val (unknown, unknownError) = tool("run_query", """{"connection":"mcp shop","sql":"DELETE FROM orders WHERE id = 1"}""")
      assertTrue(unknown, unknownError && unknown.contains("environment"))
      assertTrue(tool("list_connections", "{}").first.contains("\"writes\":\"unknown_environment\""))
      DataConnections.getInstance().save(shop.copy().apply { connectionType = ConnectionType.DEV })
      assertFalse(tool("run_query", """{"connection":"mcp shop","sql":"DELETE FROM orders WHERE id = 1"}""").second)
      assertTrue(tool("run_query", """{"connection":"mcp prod","sql":"DELETE FROM orders"}""").second)
      // The switch of the connection blocks the MCP writes, also when the setting allows them.
      DataConnections.getInstance().save(shop.copy().apply { connectionType = ConnectionType.DEV; aiReadOnly = true })
      val (aiOnly, aiOnlyError) = tool("run_query", """{"connection":"mcp shop","sql":"DELETE FROM orders"}""")
      assertTrue(aiOnly, aiOnlyError && aiOnly.contains("does not allow changes from AI"))
      assertTrue(tool("list_connections", "{}").first.contains("\"writes\":\"ai_read_only\""))
      // A production word in the host refuses a write on a connection that the user marked dev.
      DataConnections.getInstance().save(shop.copy().apply { connectionType = ConnectionType.DEV; host = "orders-prod.example.com" })
      val (looks, looksError) = tool("run_query", """{"connection":"mcp shop","sql":"DELETE FROM orders"}""")
      assertTrue(looks, looksError && looks.contains("looks like production"))
      DataConnections.getInstance().save(shop.copy().apply { confirmWrites = true })
      val (confirm, confirmError) = tool("run_query", """{"connection":"mcp shop","sql":"DELETE FROM orders"}""")
      assertTrue(confirm, confirmError)
      assertEquals("4", JsonParser.parseString(tool("run_query", """{"connection":"mcp shop","sql":"SELECT COUNT(*) FROM orders"}""").first)
        .asJsonObject.getAsJsonArray("rows")[0].asJsonArray[0].asString)

      assertEquals(-32601, rpc("unknown/method").getAsJsonObject("error").get("code").asInt)
      assertTrue(McpServer.clientConfig(server.url, "test-token").contains("\"Authorization\": \"Bearer test-token\""))
    }
    finally {
      AiSettings.mcpAllowWrites = writes
      server.close()
      all.forEach { DataConnections.getInstance().remove(it.id) }
      Files.deleteIfExists(file)
    }
  }
}
