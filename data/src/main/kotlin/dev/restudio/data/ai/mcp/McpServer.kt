package dev.restudio.data.ai.mcp

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.logger
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * A local MCP server with the Streamable HTTP transport. It listens only on the loopback address. Each request must
 * have the header `Authorization: Bearer <token>`. The server answers each JSON-RPC request with one JSON response; it
 * does not open event streams.
 */
class McpServer(private val tools: McpTools, private val token: String, port: Int) : AutoCloseable {
  private val executor: ExecutorService = Executors.newFixedThreadPool(4) { runnable ->
    Thread(runnable, "ReStudio Data MCP").apply { isDaemon = true }
  }
  private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0).apply {
    createContext(PATH) { exchange ->
      try {
        handle(exchange)
      }
      catch (e: Exception) {
        LOG.warn("The MCP request failed", e)
        runCatching { send(exchange, 500, null) }
      }
      finally {
        exchange.close()
      }
    }
    executor = this@McpServer.executor
    start()
  }

  /** The port that the server listens on. */
  val port: Int get() = server.address.port

  val url: String get() = "http://127.0.0.1:$port$PATH"

  private fun handle(exchange: HttpExchange) {
    // A web page can send requests to a local port. The check of the origin blocks a page of another site.
    val origin = exchange.requestHeaders.getFirst("Origin")
    if (origin != null && !isLocalOrigin(origin)) return send(exchange, 403, error(JsonNull.INSTANCE, -32600, "The origin is not allowed"))
    val auth = exchange.requestHeaders.getFirst("Authorization").orEmpty()
    if (!MessageDigest.isEqual(auth.toByteArray(), "Bearer $token".toByteArray())) {
      exchange.responseHeaders.add("WWW-Authenticate", "Bearer")
      return send(exchange, 401, error(JsonNull.INSTANCE, -32600, "A valid bearer token is required"))
    }
    // The server has no event stream (GET) and no session to end (DELETE).
    if (exchange.requestMethod != "POST") return send(exchange, 405, null)
    val body = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
    val message = try {
      JsonParser.parseString(body)
    }
    catch (_: Exception) {
      return send(exchange, 400, error(JsonNull.INSTANCE, -32700, "The body is not JSON"))
    }
    val response: JsonElement? = when {
      message.isJsonArray -> JsonArray().apply { message.asJsonArray.mapNotNull { dispatch(it) }.forEach(::add) }.takeIf { it.size() > 0 }
      else -> dispatch(message)
    }
    // A notification or a response of the client gets no answer.
    if (response == null) send(exchange, 202, null) else send(exchange, 200, response)
  }

  /** Handles one JSON-RPC message. It gives null for a notification. */
  fun dispatch(message: JsonElement): JsonElement? {
    if (!message.isJsonObject) return error(JsonNull.INSTANCE, -32600, "The request is not an object")
    val request = message.asJsonObject
    val id = request.get("id")
    val method = request.get("method")?.takeIf { it.isJsonPrimitive }?.asString
    if (id == null || id.isJsonNull) return null
    if (method == null) return null
    val params = request.getAsJsonObject("params") ?: JsonObject()
    return try {
      result(id, when (method) {
        "initialize" -> initialize(params)
        "ping" -> JsonObject()
        "tools/list" -> JsonObject().apply { add("tools", tools.definitions()) }
        "tools/call" -> callTool(params)
        else -> return error(id, -32601, "Unknown method: $method")
      })
    }
    catch (e: Exception) {
      error(id, -32603, e.message ?: e.javaClass.simpleName)
    }
  }

  private fun initialize(params: JsonObject): JsonObject {
    val requested = params.get("protocolVersion")?.takeIf { it.isJsonPrimitive }?.asString
    return JsonObject().apply {
      addProperty("protocolVersion", requested?.takeIf { it in PROTOCOL_VERSIONS } ?: PROTOCOL_VERSIONS.first())
      add("capabilities", JsonObject().apply { add("tools", JsonObject().apply { addProperty("listChanged", false) }) })
      add("serverInfo", JsonObject().apply {
        addProperty("name", "restudio-data")
        addProperty("version", "1.0")
      })
      addProperty("instructions", "Tools for the database connections of the ReStudio IDE. Call list_connections first.")
    }
  }

  private fun callTool(params: JsonObject): JsonObject {
    val name = params.get("name")?.asString.orEmpty()
    val arguments = params.getAsJsonObject("arguments") ?: JsonObject()
    val (text, isError) = try {
      GSON.toJson(tools.call(name, arguments)) to false
    }
    catch (e: McpToolError) {
      e.message.orEmpty() to true
    }
    return JsonObject().apply {
      add("content", JsonArray().apply {
        add(JsonObject().apply {
          addProperty("type", "text")
          addProperty("text", text)
        })
      })
      addProperty("isError", isError)
    }
  }

  private fun send(exchange: HttpExchange, status: Int, body: JsonElement?) {
    if (body == null) {
      exchange.sendResponseHeaders(status, -1)
      return
    }
    val bytes = GSON.toJson(body).toByteArray(Charsets.UTF_8)
    exchange.responseHeaders.add("Content-Type", "application/json")
    exchange.sendResponseHeaders(status, bytes.size.toLong())
    exchange.responseBody.use { it.write(bytes) }
  }

  override fun close() {
    server.stop(0)
    executor.shutdownNow()
    tools.close()
  }

  companion object {
    const val PATH = "/mcp"

    /** The protocol versions of the server. The first one is the answer to an unknown version. */
    val PROTOCOL_VERSIONS = listOf("2025-06-18", "2025-11-25", "2025-03-26", "2024-11-05")
    private val GSON = GsonBuilder().serializeNulls().create()
    private val LOG = logger<McpServer>()

    private fun isLocalOrigin(origin: String): Boolean {
      val host = runCatching { URI(origin).host }.getOrNull() ?: return false
      return host == "localhost" || host == "127.0.0.1" || host == "[::1]" || host == "::1"
    }

    private fun result(id: JsonElement, result: JsonElement) = JsonObject().apply {
      addProperty("jsonrpc", "2.0")
      add("id", id)
      add("result", result)
    }

    private fun error(id: JsonElement, code: Int, message: String) = JsonObject().apply {
      addProperty("jsonrpc", "2.0")
      add("id", id)
      add("error", JsonObject().apply {
        addProperty("code", code)
        addProperty("message", message)
      })
    }

    /** The configuration of an MCP client, for example Claude Code or Claude Desktop, for the server at [url]. */
    fun clientConfig(url: String, token: String): String = """
      {
        "mcpServers": {
          "restudio-data": {
            "type": "http",
            "url": "$url",
            "headers": { "Authorization": "Bearer $token" }
          }
        }
      }
    """.trimIndent()
  }
}
