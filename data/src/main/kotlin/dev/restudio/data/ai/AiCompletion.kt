package dev.restudio.data.ai

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/** The text before and after the caret. The model writes the text between them. */
data class AiCompletionContext(val prefix: String, val suffix: String)

/**
 * The code completion of the editor with a local model. It uses the fill-in-the-middle API of the server:
 * `/infill` of llama.cpp, or else `/v1/completions` with `suffix` (Ollama, vLLM).
 */
class AiCompletionClient(
  /** The address of the server, with or without `/v1`. */
  baseUrl: String,
  private val model: String,
  private val apiKey: String? = null,
  private val http: HttpClient = defaultHttp,
) {
  private val root = baseUrl.trimEnd('/').removeSuffix("/v1")

  enum class Api { INFILL, COMPLETIONS }

  /** Gives the completion for [context], or an empty text. The future stops the request when it is cancelled. */
  fun complete(context: AiCompletionContext, maxTokens: Int = MAX_TOKENS): CompletableFuture<String> {
    val known = apis[root]
    if (known != null) return send(known, context, maxTokens)
    // The first request finds the API of the server. A server without /infill answers 404.
    return send(Api.INFILL, context, maxTokens).handle { text, error ->
      when {
        error == null -> {
          apis[root] = Api.INFILL
          CompletableFuture.completedFuture(text)
        }
        (error.cause ?: error) is NoInfill -> {
          apis[root] = Api.COMPLETIONS
          send(Api.COMPLETIONS, context, maxTokens)
        }
        else -> CompletableFuture.failedFuture(error.cause ?: error)
      }
    }.thenCompose { it }
  }

  private fun send(api: Api, context: AiCompletionContext, maxTokens: Int): CompletableFuture<String> {
    val url = if (api == Api.INFILL) "$root/infill" else "$root/v1/completions"
    val builder = HttpRequest.newBuilder(URI.create(url)).timeout(TIMEOUT)
      .header("Content-Type", "application/json")
      .POST(HttpRequest.BodyPublishers.ofString(body(api, context, model, maxTokens).toString()))
    if (!apiKey.isNullOrEmpty()) builder.header("Authorization", "Bearer $apiKey")
    return http.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString()).thenApply { response ->
      val status = response.statusCode()
      if (api == Api.INFILL && (status == 404 || status == 405)) throw NoInfill()
      if (status !in 200..299) throw AiException(AiClient.errorMessage(status, response.body()))
      AiCompletionText.clean(parse(api, response.body()), context.suffix, context.prefix)
    }
  }

  /** The server has no `/infill`. */
  private class NoInfill : RuntimeException("no infill", null, false, false)

  companion object {
    const val MAX_TOKENS = 128
    const val MAX_PREFIX = 6_000
    const val MAX_SUFFIX = 2_000
    private val TIMEOUT = Duration.ofSeconds(20)
    private val defaultHttp: HttpClient by lazy { HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build() }

    /** The API of each server, after the first request. */
    private val apis = ConcurrentHashMap<String, Api>()

    /** Forgets the found APIs, for example after a change of the settings. */
    fun reset() = apis.clear()

    /** The context of the caret at [offset] in [text], with the limits of the request. */
    fun context(text: CharSequence, offset: Int): AiCompletionContext {
      var start = (offset - MAX_PREFIX).coerceAtLeast(0)
      // A cut prefix starts at a whole line, so the model sees no half line.
      if (start > 0) text.indexOf('\n', start).takeIf { it in start until offset }?.let { start = it + 1 }
      var end = (offset + MAX_SUFFIX).coerceAtMost(text.length)
      if (end < text.length) text.lastIndexOf('\n', end).takeIf { it > offset }?.let { end = it }
      return AiCompletionContext(text.substring(start, offset), text.substring(offset, end))
    }

    fun body(api: Api, context: AiCompletionContext, model: String, maxTokens: Int): JsonObject = JsonObject().apply {
      if (api == Api.INFILL) {
        addProperty("input_prefix", context.prefix)
        addProperty("input_suffix", context.suffix)
        addProperty("n_predict", maxTokens)
        addProperty("cache_prompt", true)
      }
      else {
        if (model.isNotEmpty()) addProperty("model", model)
        addProperty("prompt", context.prefix)
        addProperty("suffix", context.suffix)
        addProperty("max_tokens", maxTokens)
      }
      addProperty("temperature", 0)
      addProperty("stream", false)
    }

    /** The text of the answer: `content` of `/infill`, or `choices[0].text` of `/v1/completions`. */
    fun parse(api: Api, body: String): String {
      val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return ""
      return if (api == Api.INFILL) json.get("content")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
      else json.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject?.get("text")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
    }
  }
}

/** Makes the answer of the model fit at the caret. */
object AiCompletionText {
  const val MAX_LINES = 12

  private val SPECIAL = Regex("<\\|[a-z_]+\\|>|<(fim|FIM)_[a-z]+>|</s>")

  /**
   * The text to show at the caret. [prefix] and [suffix] are the text before and after the caret. The cleaning removes
   * the space that the line already has before the caret, and the closing lines that are already after the caret.
   */
  fun clean(answer: String, suffix: String, prefix: String = ""): String {
    var text = answer.substringBefore("<|endoftext|>").substringBefore("<|file_sep|>").replace(SPECIAL, "")
    text = text.trimEnd()
    // A blank line ends the block that the model completes.
    val blank = Regex("\n[ \t]*\n").find(text)
    if (blank != null) text = text.substring(0, blank.range.first)
    text = text.lines().take(MAX_LINES).joinToString("\n").trimEnd()
    // The line has the space before the caret already, for example after "return ".
    if (prefix.endsWith(' ') || prefix.endsWith('\t')) text = text.trimStart(' ', '\t')
    // The model often writes again the rest of the line after the caret. That text is already there.
    val rest = suffix.substringBefore('\n').trim()
    if (rest.isNotEmpty() && text.trimEnd().endsWith(rest)) text = text.trimEnd().removeSuffix(rest).trimEnd()
    text = removeNextLines(text, suffix)
    return if (text.isBlank()) "" else text
  }

  /**
   * Removes the last lines of [text] that are the same as the next lines after the caret, for example a closing "}".
   * It removes them only when [text] closes more brackets than it opens, so a complete inner block stays.
   */
  private fun removeNextLines(text: String, suffix: String): String {
    val next = suffix.substringAfter('\n', "").lines().map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_LINES)
    val lines = text.lines()
    if (next.isEmpty() || lines.size < 2 || balance(text) >= 0) return text
    for (count in minOf(lines.size - 1, next.size) downTo 1) {
      val tail = lines.takeLast(count).map { it.trim() }
      if (tail == next.take(count)) {
        val kept = lines.dropLast(count).joinToString("\n").trimEnd()
        if (balance(kept) >= 0) return kept
      }
    }
    return text
  }

  /** The opened brackets minus the closed brackets of [text]. */
  private fun balance(text: String): Int = text.count { it in "({[" } - text.count { it in ")}]" }
}
