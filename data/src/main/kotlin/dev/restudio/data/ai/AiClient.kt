package dev.restudio.data.ai

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CancellationException

/** The settings of one AI request. [apiKey] goes only into a request header, never into a log or an error. */
data class AiEndpoint(
  val provider: AiProvider,
  val baseUrl: String,
  val model: String,
  val apiKey: String?,
  val maxTokens: Int,
  /** The program of [AiProvider.CLAUDE_CODE], or the full command of [AiProvider.COMMAND]. */
  val command: String = "",
)

/** An error of the AI service. The message comes from the service; it never contains the API key. */
class AiException(message: String) : IOException(message)

/** The service could not be reached, or the connection closed before the answer. A retry can open a new connection. */
class AiConnectionError(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Sends a request to the AI service and streams the answer. It uses the JDK HTTP client and server-sent events.
 *
 * The Anthropic provider calls the Messages API. The OpenAI-compatible provider calls `chat/completions`, so local
 * models in Ollama or LM Studio work. The command-line providers do not use HTTP: [AiCommand] runs them.
 */
class AiClient(private val endpoint: AiEndpoint, private val http: HttpClient = defaultHttp) {
  /**
   * Sends [body] and gives the lines of the event stream. It throws [AiException] when the service cannot be reached or
   * answers with an HTTP error. Close the stream after the read.
   */
  fun stream(body: JsonObject): java.util.stream.Stream<String> {
    val response = try {
      http.send(httpRequest(body), HttpResponse.BodyHandlers.ofLines())
    }
    catch (e: IOException) {
      throw AiConnectionError("Cannot reach the AI service at ${endpoint.baseUrl}: ${e.message ?: e.javaClass.simpleName}", e)
    }
    if (response.statusCode() !in 200..299) {
      val text = response.body().use { lines -> lines.iterator().asSequence().joinToString("\n") }
      throw AiException(errorMessage(response.statusCode(), text))
    }
    return response.body()
  }

  /**
   * Gives the model names of the service, sorted. The OpenAI-compatible provider calls `models` (llama-server, Ollama
   * and LM Studio have it), and the Anthropic provider calls `/v1/models`. The call blocks, so do not call it on the EDT.
   */
  fun models(): List<String> {
    val anthropic = endpoint.provider == AiProvider.ANTHROPIC
    val url = endpoint.baseUrl.trimEnd('/') + if (anthropic) "/v1/models?limit=1000" else "/models"
    val builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).GET()
    val key = endpoint.apiKey?.takeIf { it.isNotBlank() }
    if (anthropic) {
      builder.header("anthropic-version", ANTHROPIC_VERSION)
      if (key != null) builder.header("x-api-key", key)
    }
    else if (key != null) builder.header("Authorization", "Bearer $key")
    val response = try {
      http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }
    catch (e: IOException) {
      throw AiException("Cannot reach the AI service at ${endpoint.baseUrl}: ${e.message ?: e.javaClass.simpleName}")
    }
    if (response.statusCode() !in 200..299) throw AiException(errorMessage(response.statusCode(), response.body()))
    return parseModels(response.body())
  }

  /**
   * Sends [request] and gives the full answer. [onText] gets each part of the answer while it arrives. The call blocks,
   * so do not call it on the EDT. [cancelled] stops the read when it gives true.
   */
  fun complete(request: AiRequest, cancelled: () -> Boolean = { false }, onText: (String) -> Unit = {}): String {
    require(endpoint.provider != AiProvider.OFF) { "The AI is off" }
    if (endpoint.provider.isCommand) return AiCommand(endpoint).complete(request, cancelled, onText)
    val http = httpRequest(request)
    val response = try {
      this.http.send(http, HttpResponse.BodyHandlers.ofLines())
    }
    catch (e: IOException) {
      throw AiException("Cannot reach the AI service at ${endpoint.baseUrl}: ${e.message ?: e.javaClass.simpleName}")
    }
    val answer = StringBuilder()
    response.body().use { lines ->
      if (response.statusCode() !in 200..299) {
        throw AiException(errorMessage(response.statusCode(), lines.iterator().asSequence().joinToString("\n")))
      }
      val parser = if (endpoint.provider == AiProvider.ANTHROPIC) AnthropicStream() else OpenAiStream()
      for (line in lines.iterator()) {
        if (cancelled()) throw CancellationException()
        if (!line.startsWith("data:")) continue
        val data = line.removePrefix("data:").trim()
        if (data.isEmpty()) continue
        if (data == "[DONE]") break
        val text = parser.accept(JsonParser.parseString(data).asJsonObject)
        if (text.isNotEmpty()) {
          answer.append(text)
          onText(text)
        }
        if (parser.done) break
      }
      parser.finish()
    }
    return answer.toString()
  }

  /** The HTTP request of [request], with its JSON body. */
  fun httpRequest(request: AiRequest): HttpRequest = httpRequest(body(request))

  /** The streaming HTTP request with the JSON [body], with the headers of the provider. */
  fun httpRequest(body: JsonObject): HttpRequest {
    val builder = HttpRequest.newBuilder(URI.create(url()))
      .timeout(REQUEST_TIMEOUT)
      .header("Content-Type", "application/json")
      .header("Accept", "text/event-stream")
    val key = endpoint.apiKey?.takeIf { it.isNotBlank() }
    if (endpoint.provider == AiProvider.ANTHROPIC) {
      builder.header("anthropic-version", ANTHROPIC_VERSION)
      if (key != null) builder.header("x-api-key", key)
      if (usesFallbacks()) builder.header("anthropic-beta", FALLBACK_BETA)
    }
    else if (key != null) builder.header("Authorization", "Bearer $key")
    return builder.POST(HttpRequest.BodyPublishers.ofString(body.toString())).build()
  }

  fun url(): String = endpoint.baseUrl.trimEnd('/') + if (endpoint.provider == AiProvider.ANTHROPIC) "/v1/messages" else "/chat/completions"

  /** The JSON body of [request]. */
  fun body(request: AiRequest): JsonObject = JsonObject().apply {
    addProperty("model", endpoint.model)
    addProperty("max_tokens", endpoint.maxTokens)
    addProperty("stream", true)
    val messages = JsonArray()
    if (endpoint.provider == AiProvider.ANTHROPIC) {
      addProperty("system", request.system)
      // A refusal of the model goes to another model of the service. Only the newest models have the fallbacks.
      if (usesFallbacks()) addProperty("fallbacks", "default")
    }
    else messages.add(message("system", request.system))
    messages.add(message("user", request.user))
    add("messages", messages)
  }

  private fun usesFallbacks(): Boolean =
    endpoint.provider == AiProvider.ANTHROPIC && endpoint.baseUrl.trimEnd('/') == AiProvider.ANTHROPIC.defaultBaseUrl && endpoint.model in FALLBACK_MODELS

  private fun message(role: String, content: String) = JsonObject().apply {
    addProperty("role", role)
    addProperty("content", content)
  }

  /** Reads one event of a stream. It gives the new text of the answer. */
  private interface StreamParser {
    val done: Boolean
    fun accept(event: JsonObject): String

    /** Checks the end of the stream. */
    fun finish() = Unit
  }

  private class AnthropicStream : StreamParser {
    override var done = false
    private var stopReason: String? = null

    override fun accept(event: JsonObject): String = when (event.string("type")) {
      "content_block_delta" -> event.getAsJsonObject("delta")?.takeIf { it.string("type") == "text_delta" }?.string("text").orEmpty()
      "message_delta" -> {
        stopReason = event.getAsJsonObject("delta")?.string("stop_reason") ?: stopReason
        ""
      }
      "message_stop" -> {
        done = true
        ""
      }
      "error" -> throw AiException(event.getAsJsonObject("error")?.string("message") ?: "The AI service stopped with an error")
      else -> ""
    }

    override fun finish() {
      if (stopReason == "refusal") throw AiException("The model declined to answer this request.")
    }
  }

  private class OpenAiStream : StreamParser {
    override var done = false

    override fun accept(event: JsonObject): String {
      event.getAsJsonObject("error")?.let { throw AiException(it.string("message") ?: "The AI service stopped with an error") }
      val choice = event.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject ?: return ""
      if (choice.string("finish_reason") != null) done = true
      return choice.getAsJsonObject("delta")?.string("content").orEmpty()
    }
  }

  companion object {
    const val ANTHROPIC_VERSION = "2026-10-21"
    const val FALLBACK_BETA = "server-side-fallback-2026-07-01"
    private val FALLBACK_MODELS = setOf("claude-opus-5-5", "claude-opus-5", "claude-fable-5-2", "claude-fable-5-1", "claude-sonnet-5-5")
    private val REQUEST_TIMEOUT = Duration.ofMinutes(10)
    private val defaultHttp: HttpClient by lazy { HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build() }

    /** The client of the IDE settings. It reads the API key from the password safe, so do not call it on the EDT. */
    fun fromSettings(): AiClient = AiClient(
      AiEndpoint(
        AiSettings.provider, AiSettings.effectiveBaseUrl, AiSettings.effectiveModel,
        if (AiSettings.provider.isCommand) null else AiSecrets.apiKey,
        AiSettings.maxTokens.coerceAtLeast(256), AiSettings.command,
      ),
    )

    /** The model names in a model list: `data[].id` (OpenAI, Anthropic) or `models[].name` (Ollama). */
    fun parseModels(body: String): List<String> {
      val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
        ?: throw AiException("The service did not answer with a model list.")
      val ids = (json.getAsJsonArray("data") ?: JsonArray()).mapNotNull { it.asJsonObject.get("id")?.asString } +
                (json.getAsJsonArray("models") ?: JsonArray()).mapNotNull { (it.asJsonObject.get("model") ?: it.asJsonObject.get("name"))?.asString }
      return ids.distinct().sorted()
    }

    /** The message of an HTTP error, from the JSON error of the service when it has one. */
    fun errorMessage(status: Int, body: String): String {
      val detail = runCatching {
        val json = JsonParser.parseString(body)
        val error = if (json.isJsonObject) json.asJsonObject.get("error") else null
        when {
          error == null -> null
          error.isJsonObject -> error.asJsonObject.string("message")
          error.isJsonPrimitive -> error.asString
          else -> null
        }
      }.getOrNull() ?: body.take(300)
      return "The AI service answered HTTP $status: $detail"
    }

    private fun JsonObject.string(name: String): String? = get(name)?.takeIf { it.isJsonPrimitive }?.asString
  }
}
