package dev.restudio.data.ai.agent

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * One MCP server of the agent settings. A server has a [command] (stdio) or a [url] (streamable HTTP). The values
 * can use `${env:NAME}`, so a token can stay in an environment variable and out of the IDE settings.
 */
data class AgentMcpServer(
  val name: String,
  val command: List<String> = emptyList(),
  val env: Map<String, String> = emptyMap(),
  val url: String = "",
  val headers: Map<String, String> = emptyMap(),
)

/** One tool of an MCP server, with the [name] that the model sees. */
data class AgentMcpTool(val server: String, val tool: String, val name: String, val description: String, val schema: JsonObject, val readOnly: Boolean)

/** An error of an MCP server: the server did not start, or it answered with an error. */
class AgentMcpError(message: String) : Exception(message)

/**
 * The MCP servers of the agent settings, in the format of Claude Desktop, Cline and Cursor:
 * `{"mcpServers": {"name": {"command": "npx", "args": [...], "env": {...}}, "other": {"url": "https://...", "headers": {...}}}}`.
 */
object AgentMcpConfig {
  /** The servers of [json]. An empty text gives no servers. It throws [AgentMcpError] for a wrong text. */
  fun parse(json: String, env: (String) -> String? = System::getenv): List<AgentMcpServer> {
    if (json.isBlank()) return emptyList()
    val root = runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull() ?: throw AgentMcpError("The MCP settings are not a JSON object.")
    val servers = (root.get("mcpServers") ?: root.get("servers") ?: root).takeIf { it.isJsonObject }?.asJsonObject
      ?: throw AgentMcpError("The MCP settings have no \"mcpServers\" object.")
    return servers.entrySet().filter { (_, value) -> value.isJsonObject && value.asJsonObject.get("disabled")?.asBoolean != true }.map { (name, value) ->
      val server = value.asJsonObject
      fun text(element: JsonElement?) = element?.takeIf { it.isJsonPrimitive }?.asString?.let { expand(it, env) }
      fun map(key: String) = server.getAsJsonObject(key)?.entrySet()?.associate { (k, v) -> k to (text(v) ?: "") } ?: emptyMap()
      val command = text(server.get("command"))?.let { listOf(it) + (server.getAsJsonArray("args")?.mapNotNull { text(it) } ?: emptyList()) } ?: emptyList()
      val url = text(server.get("url")) ?: text(server.get("serverUrl")) ?: ""
      if (command.isEmpty() && url.isEmpty()) throw AgentMcpError("The MCP server $name has no \"command\" and no \"url\".")
      AgentMcpServer(name, command, map("env"), url, map("headers"))
    }
  }

  private val VARIABLE = Regex("""\$\{env:([A-Za-z_][A-Za-z0-9_]*)}""")

  /** Puts the values of the environment variables into the `${env:NAME}` parts of [text]. */
  fun expand(text: String, env: (String) -> String?): String = VARIABLE.replace(text) { env(it.groupValues[1]).orEmpty() }
}

/** The JSON-RPC connection to one MCP server. */
internal interface McpConnection : Closeable {
  fun request(method: String, params: JsonObject?, timeout: Duration): JsonObject

  fun notify(method: String, params: JsonObject?)
}

/** A server that runs as a process and speaks JSON-RPC on its standard input and output, one message on each line. */
internal class StdioConnection(server: AgentMcpServer, directory: Path) : McpConnection {
  private val process: Process
  private val writer: OutputStreamWriter
  private val ids = AtomicInteger()
  private val pending = ConcurrentHashMap<Int, CompletableFuture<JsonObject>>()
  private val errors = StringBuffer()

  init {
    val builder = ProcessBuilder(command(server.command)).directory(directory.toFile())
    builder.environment().putAll(server.env)
    process = try {
      builder.start()
    }
    catch (e: java.io.IOException) {
      throw AgentMcpError("Cannot start ${server.command.first()}: ${e.message}")
    }
    writer = OutputStreamWriter(process.outputStream, StandardCharsets.UTF_8)
    thread("MCP ${server.name} output") { read(BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8))) }
    thread("MCP ${server.name} errors") {
      BufferedReader(InputStreamReader(process.errorStream, StandardCharsets.UTF_8)).lineSequence().forEach { line ->
        errors.append(line).append('\n')
        if (errors.length > MAX_ERRORS) errors.delete(0, errors.length - MAX_ERRORS)
      }
    }
  }

  override fun request(method: String, params: JsonObject?, timeout: Duration): JsonObject {
    val id = ids.incrementAndGet()
    val answer = CompletableFuture<JsonObject>()
    pending[id] = answer
    send(message(method, params).apply { addProperty("id", id) })
    return try {
      answer.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
    }
    catch (_: TimeoutException) {
      throw AgentMcpError("The server did not answer $method in ${timeout.seconds} seconds.")
    }
    catch (e: java.util.concurrent.ExecutionException) {
      throw e.cause as? AgentMcpError ?: AgentMcpError(e.cause?.message ?: "The server stopped.")
    }
    finally {
      pending.remove(id)
    }
  }

  override fun notify(method: String, params: JsonObject?) = send(message(method, params))

  @Synchronized
  private fun send(message: JsonObject) {
    if (!process.isAlive) throw AgentMcpError("The server stopped." + lastErrors())
    writer.write(message.toString())
    writer.write("\n")
    writer.flush()
  }

  private fun read(reader: BufferedReader) {
    reader.lineSequence().forEach { line ->
      val json = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: return@forEach
      val id = json.get("id")?.takeIf { it.isJsonPrimitive }
      when {
        // A request of the server: the client answers ping and refuses the rest.
        json.has("method") && id != null -> send(JsonObject().apply {
          addProperty("jsonrpc", "2.0")
          add("id", id)
          if (json.get("method").asString == "ping") add("result", JsonObject())
          else add("error", JsonObject().apply {
            addProperty("code", -32601)
            addProperty("message", "The client does not support this method.")
          })
        })
        id != null -> pending[runCatching { id.asInt }.getOrNull()]?.complete(json)
      }
    }
    val stopped = AgentMcpError("The server stopped." + lastErrors())
    pending.values.forEach { it.completeExceptionally(stopped) }
  }

  private fun lastErrors(): String = errors.toString().trim().takeIf { it.isNotEmpty() }?.let { " Its last output:\n" + it.takeLast(1_000) } ?: ""

  override fun close() {
    runCatching { writer.close() }
    process.toHandle().descendants().forEach { it.destroy() }
    process.destroy()
    if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
  }

  private companion object {
    const val MAX_ERRORS = 8_000

    /** On Windows, `npx` and the other commands are batch files, so they need `cmd /c`. */
    fun command(command: List<String>): List<String> =
      if (System.getProperty("os.name").startsWith("Windows")) listOf("cmd.exe", "/c") + command else command

    fun thread(name: String, body: () -> Unit) = Thread(body, name).apply { isDaemon = true }.start()
  }
}

/** A server with the streamable HTTP transport: each message is a POST, the answer is JSON or an event stream. */
internal class HttpConnection(private val server: AgentMcpServer, private val http: HttpClient) : McpConnection {
  private val ids = AtomicInteger()

  @Volatile
  private var session: String? = null

  override fun request(method: String, params: JsonObject?, timeout: Duration): JsonObject {
    val id = ids.incrementAndGet()
    val response = post(message(method, params).apply { addProperty("id", id) }, timeout)
    val type = response.headers().firstValue("Content-Type").orElse("")
    val body = response.body()
    if (!type.contains("text/event-stream")) return JsonParser.parseString(body).asJsonObject
    // The event stream can carry requests and notifications of the server before the answer.
    for (line in body.lineSequence()) {
      if (!line.startsWith("data:")) continue
      val json = runCatching { JsonParser.parseString(line.removePrefix("data:").trim()).asJsonObject }.getOrNull() ?: continue
      if (json.get("id")?.takeIf { it.isJsonPrimitive }?.asString == id.toString() && !json.has("method")) return json
    }
    throw AgentMcpError("The server sent no answer to $method.")
  }

  override fun notify(method: String, params: JsonObject?) {
    post(message(method, params), Duration.ofSeconds(30))
  }

  private fun post(message: JsonObject, timeout: Duration): HttpResponse<String> {
    val builder = HttpRequest.newBuilder(URI.create(server.url)).timeout(timeout)
      .header("Content-Type", "application/json")
      .header("Accept", "application/json, text/event-stream")
      .POST(HttpRequest.BodyPublishers.ofString(message.toString()))
    session?.let { builder.header("Mcp-Session-Id", it) }
    server.headers.forEach { (name, value) -> builder.header(name, value) }
    val response = try {
      http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }
    catch (e: java.io.IOException) {
      throw AgentMcpError("Cannot reach ${server.url}: ${e.message ?: e.javaClass.simpleName}")
    }
    response.headers().firstValue("Mcp-Session-Id").ifPresent { session = it }
    if (response.statusCode() !in 200..299) throw AgentMcpError("HTTP ${response.statusCode()} from ${server.url}: ${response.body().take(300)}")
    return response
  }

  override fun close() = Unit
}

private fun message(method: String, params: JsonObject?) = JsonObject().apply {
  addProperty("jsonrpc", "2.0")
  addProperty("method", method)
  if (params != null) add("params", params)
}

/** One started MCP server and its tools. */
internal class McpClient(val server: AgentMcpServer, private val connection: McpConnection) : Closeable {
  lateinit var tools: List<JsonObject>
    private set

  fun start() {
    result(connection.request("initialize", JsonObject().apply {
      addProperty("protocolVersion", PROTOCOL_VERSION)
      add("capabilities", JsonObject())
      add("clientInfo", JsonObject().apply {
        addProperty("name", "ReStudio")
        addProperty("version", "1")
      })
    }, START_TIMEOUT))
    connection.notify("notifications/initialized", null)
    val all = ArrayList<JsonObject>()
    var cursor: String? = null
    do {
      val page = result(connection.request("tools/list", cursor?.let { JsonObject().apply { addProperty("cursor", it) } }, START_TIMEOUT))
      page.getAsJsonArray("tools")?.forEach { all.add(it.asJsonObject) }
      cursor = page.get("nextCursor")?.takeIf { it.isJsonPrimitive }?.asString
    } while (cursor != null && all.size < MAX_TOOLS)
    tools = all
  }

  /** Calls the tool and gives its text. A result with isError gives an [AgentMcpError]. */
  fun call(tool: String, arguments: JsonObject, timeout: Duration): String {
    val result = result(connection.request("tools/call", JsonObject().apply {
      addProperty("name", tool)
      add("arguments", arguments)
    }, timeout))
    val text = (result.getAsJsonArray("content") ?: JsonArray()).joinToString("\n") { element ->
      val part = element.asJsonObject
      when (part.get("type")?.asString) {
        "text" -> part.get("text")?.asString.orEmpty()
        "image" -> "[An image of the type ${part.get("mimeType")?.asString ?: "unknown"}]"
        "resource" -> part.getAsJsonObject("resource")?.let { it.get("text")?.asString ?: "[Resource ${it.get("uri")?.asString}]" }.orEmpty()
        "resource_link" -> "[Resource ${part.get("uri")?.asString}]"
        else -> part.toString()
      }
    }.ifBlank { result.get("structuredContent")?.toString().orEmpty() }
    if (result.get("isError")?.asBoolean == true) throw AgentMcpError(text.ifBlank { "The tool failed." })
    return text.ifBlank { "The tool gave no output." }
  }

  private fun result(answer: JsonObject): JsonObject {
    answer.getAsJsonObject("error")?.let { throw AgentMcpError(it.get("message")?.asString ?: it.toString()) }
    return answer.getAsJsonObject("result") ?: JsonObject()
  }

  override fun close() = connection.close()

  companion object {
    const val PROTOCOL_VERSION = "2025-06-18"
    const val MAX_TOOLS = 500
    val START_TIMEOUT: Duration = Duration.ofSeconds(60)
  }
}

/**
 * The MCP servers of the agent. It starts the servers at the first use and keeps them running, so the next tasks
 * do not wait. A server that fails gives an error in [errors], and the other servers still work.
 */
class AgentMcp(private val servers: List<AgentMcpServer>, private val directory: Path, private val http: HttpClient = defaultHttp) : Closeable {
  private val clients = LinkedHashMap<String, McpClient>()
  private val failed = LinkedHashMap<String, String>()
  private var tools: List<AgentMcpTool>? = null

  /** The errors of the servers that did not start, as "server: message". */
  val errors: List<String> @Synchronized get() = failed.map { (name, error) -> "$name: $error" }

  /** The tools of all servers. The first call starts the servers. */
  @Synchronized
  fun tools(): List<AgentMcpTool> {
    tools?.let { return it }
    val result = ArrayList<AgentMcpTool>()
    val names = HashSet<String>()
    for (server in servers) {
      val client = try {
        val connection = if (server.url.isNotEmpty()) HttpConnection(server, http) else StdioConnection(server, directory)
        McpClient(server, connection).also {
          try {
            it.start()
          }
          catch (e: Exception) {
            it.close()
            throw e
          }
        }
      }
      catch (e: Exception) {
        failed[server.name] = e.message ?: e.javaClass.simpleName
        continue
      }
      clients[server.name] = client
      for (tool in client.tools) {
        val toolName = tool.get("name")?.asString ?: continue
        val name = uniqueName(server.name, toolName, names)
        val schema = tool.getAsJsonObject("inputSchema") ?: JsonObject().apply { addProperty("type", "object") }
        val readOnly = tool.getAsJsonObject("annotations")?.get("readOnlyHint")?.asBoolean == true
        val description = (tool.get("description")?.asString ?: toolName) + " (MCP server ${server.name})"
        result.add(AgentMcpTool(server.name, toolName, name, description, schema, readOnly))
      }
    }
    tools = result
    return result
  }

  /** Calls the tool with the [name] that the model sees. */
  fun call(name: String, arguments: JsonObject): String {
    val tool = tools().firstOrNull { it.name == name } ?: throw AgentMcpError("Unknown MCP tool: $name")
    val client = synchronized(this) { clients[tool.server] } ?: throw AgentMcpError("The MCP server ${tool.server} does not run.")
    return client.call(tool.tool, arguments, CALL_TIMEOUT)
  }

  @Synchronized
  override fun close() {
    clients.values.forEach { runCatching { it.close() } }
    clients.clear()
    tools = null
  }

  companion object {
    val CALL_TIMEOUT: Duration = Duration.ofMinutes(5)
    private val defaultHttp: HttpClient by lazy { HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build() }

    /** The tool name for the model: `mcp_<server>_<tool>`, with only the characters that the APIs allow, at most 64. */
    fun uniqueName(server: String, tool: String, used: MutableSet<String>): String {
      val clean = { text: String -> text.replace(Regex("[^A-Za-z0-9_-]"), "_") }
      val base = "mcp_${clean(server)}_${clean(tool)}".take(64)
      var name = base
      var index = 2
      while (!used.add(name)) name = base.take(60) + "_" + index++
      return name
    }
  }
}
