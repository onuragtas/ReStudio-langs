package dev.restudio.data.ai.agent

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.restudio.data.ai.AiClient
import dev.restudio.data.ai.AiEndpoint
import dev.restudio.data.ai.AiException
import dev.restudio.data.ai.AiProvider
import java.net.http.HttpClient
import java.io.IOException
import java.util.concurrent.CancellationException

enum class AgentRole { USER, ASSISTANT, TOOL }

/** A call of a tool that the model asks for. [arguments] is the JSON text of the arguments. */
data class AgentToolCall(val id: String, val name: String, val arguments: String)

/**
 * One message of the agent conversation. An assistant message can have [calls]. A tool message has the [callId] and
 * the [toolName] of the call that it answers, and [text] is the result.
 */
data class AgentMessage(
  val role: AgentRole,
  val text: String,
  val calls: List<AgentToolCall> = emptyList(),
  val callId: String? = null,
  val toolName: String? = null,
  /** The images of a user message, for a model that reads images. A saved chat does not keep them. */
  val images: List<AgentImage> = emptyList(),
)

/** One image of a message: the media type, for example image/png, and the bytes in Base64. */
data class AgentImage(val mediaType: String, val base64: String)

/** A tool that the model can call. [schema] is the JSON schema of the arguments. */
data class AgentTool(val name: String, val description: String, val schema: JsonObject)

/** The answer of one model call: the text and the tool calls. */
data class AgentReply(
  val text: String,
  val calls: List<AgentToolCall>,
  val stopReason: String?,
  /** The tokens of the request that the service counted. Null when the service does not tell it. */
  val promptTokens: Int? = null,
  /** The tokens of the answer that the service counted. */
  val outputTokens: Int? = null,
  /** The tokens and the cost of the call. Null when the service does not tell them. */
  val usage: AgentCallUsage? = null,
)

/**
 * Sends the agent conversation to the model with the tool definitions, and reads the streamed answer.
 *
 * The OpenAI-compatible provider uses `tools` and `tool_calls` of the chat completions API, so llama.cpp
 * `llama-server --jinja`, Ollama, LM Studio and vLLM work. The Anthropic provider uses `tool_use` blocks. Some local
 * models write a call as text in `<tool_call>` tags. [AgentChat] reads these calls also.
 */
class AgentChat(
  private val endpoint: AiEndpoint,
  http: HttpClient? = null,
  /** The `reasoning_effort` of the OpenAI-compatible request. Empty sends none: some chat templates accept only some values. */
  private val reasoningEffort: String = "",
  /** The `frequency_penalty` of the OpenAI-compatible request. 0 sends none. A value above 0 makes a loop less likely. */
  private val frequencyPenalty: Double = 0.0,
  /** The `presence_penalty` of the OpenAI-compatible request. 0 sends none. */
  private val presencePenalty: Double = 0.0,
) {
  private val client = if (http == null) AiClient(endpoint) else AiClient(endpoint, http)

  init {
    require(endpoint.provider in SUPPORTED) { "The agent needs the Anthropic or the OpenAI-compatible provider" }
  }

  /**
   * Sends the conversation and gives the answer. [onText] gets each part of the text while it arrives. The call
   * blocks, so do not call it on the EDT. [cancelled] stops the read when it gives true.
   */
  fun send(
    system: String,
    messages: List<AgentMessage>,
    tools: List<AgentTool>,
    cancelled: () -> Boolean = { false },
    onText: (String) -> Unit = {},
    /** Gets the reasoning of the model while it arrives. It does not go back into the conversation. */
    onThinking: (String) -> Unit = {},
  ): AgentReply {
    val body = body(system, messages, tools)
    var attempt = 0
    while (true) {
      // A new connection and parser for each attempt. The retry only runs before any text reaches the user.
      var emitted = false
      val repetition = RepetitionDetector()
      var looped = false
      val text: (String) -> Unit = { emitted = true; if (repetition.accept(it)) looped = true; onText(it) }
      val thinking: (String) -> Unit = { emitted = true; if (repetition.accept(it)) looped = true; onThinking(it) }
      val parser = if (endpoint.provider == AiProvider.ANTHROPIC) AnthropicReader(text, thinking) else OpenAiReader(text, thinking)
      try {
        client.stream(body).use { lines ->
          for (line in lines.iterator()) {
            if (cancelled()) throw CancellationException()
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data.isEmpty()) continue
            if (data == "[DONE]") break
            parser.accept(JsonParser.parseString(data).asJsonObject)
            if (looped || parser.done) break
          }
        }
        val reply = parser.reply()
        // The model fell into a loop and wrote the same lines again and again. Stop, so it does not burn the whole
        // token limit. A tool call or real text from before the loop is still used; a loop with no result is an error.
        if (looped && reply.calls.isEmpty() && reply.text.isBlank()) {
          throw AiException("The model repeated itself and was stopped. Press Retry, or change the model, the task, or " +
                            "the penalty settings.")
        }
        return if (reply.calls.isEmpty()) textCalls(reply) else reply
      }
      catch (e: AiException) {
        // A service error with a status and a body. It is not a lost connection, so do not retry it.
        throw e
      }
      catch (e: IOException) {
        if (cancelled()) throw CancellationException()
        // The connection closed before the answer. A pooled connection that the server already closed fails on the
        // first read. A retry opens a new connection. Retry only when the user saw no text yet, so no text repeats.
        if (emitted || attempt >= MAX_RETRIES) {
          throw AiException("The connection to the AI service closed before the answer was complete " +
                            "(${e.message ?: e.javaClass.simpleName}). The server may limit the time or the size of a request. Press Retry.")
        }
        attempt++
        Thread.sleep(RETRY_BACKOFF_MS * attempt)
      }
    }
  }

  /** The JSON body of one request. */
  fun body(system: String, messages: List<AgentMessage>, tools: List<AgentTool>): JsonObject = JsonObject().apply {
    addProperty("model", endpoint.model)
    addProperty("max_tokens", endpoint.maxTokens)
    addProperty("stream", true)
    if (endpoint.provider == AiProvider.ANTHROPIC) {
      addProperty("system", system)
      add("messages", anthropicMessages(messages))
      if (tools.isNotEmpty()) add("tools", JsonArray().apply {
        tools.forEach { tool ->
          add(JsonObject().apply {
            addProperty("name", tool.name)
            addProperty("description", tool.description)
            add("input_schema", tool.schema)
          })
        }
      })
    }
    else {
      if (reasoningEffort.isNotBlank()) addProperty("reasoning_effort", reasoningEffort.trim())
      if (frequencyPenalty != 0.0) addProperty("frequency_penalty", frequencyPenalty)
      if (presencePenalty != 0.0) addProperty("presence_penalty", presencePenalty)
      // The last event then has the token counts. llama-server, Ollama, LM Studio and vLLM know this option.
      add("stream_options", JsonObject().apply { addProperty("include_usage", true) })
      add("messages", openAiMessages(system, messages))
      if (tools.isNotEmpty()) add("tools", JsonArray().apply {
        tools.forEach { tool ->
          add(JsonObject().apply {
            addProperty("type", "function")
            add("function", JsonObject().apply {
              addProperty("name", tool.name)
              addProperty("description", tool.description)
              add("parameters", tool.schema)
            })
          })
        }
      })
    }
  }

  private fun openAiMessages(system: String, messages: List<AgentMessage>) = JsonArray().apply {
    add(JsonObject().apply {
      addProperty("role", "system")
      addProperty("content", system)
    })
    for (message in messages) {
      add(JsonObject().apply {
        when (message.role) {
          AgentRole.USER -> {
            addProperty("role", "user")
            if (message.images.isEmpty()) addProperty("content", message.text)
            else add("content", JsonArray().apply {
              add(JsonObject().apply {
                addProperty("type", "text")
                addProperty("text", message.text)
              })
              message.images.forEach { image ->
                add(JsonObject().apply {
                  addProperty("type", "image_url")
                  add("image_url", JsonObject().apply { addProperty("url", "data:${image.mediaType};base64,${image.base64}") })
                })
              }
            })
          }
          AgentRole.ASSISTANT -> {
            addProperty("role", "assistant")
            addProperty("content", message.text)
            if (message.calls.isNotEmpty()) add("tool_calls", JsonArray().apply {
              message.calls.forEach { call ->
                add(JsonObject().apply {
                  addProperty("id", call.id)
                  addProperty("type", "function")
                  add("function", JsonObject().apply {
                    addProperty("name", call.name)
                    addProperty("arguments", call.arguments)
                  })
                })
              }
            })
          }
          AgentRole.TOOL -> {
            addProperty("role", "tool")
            addProperty("tool_call_id", message.callId)
            addProperty("name", message.toolName)
            addProperty("content", message.text)
          }
        }
      })
    }
  }

  /** The Anthropic messages. The results of the tools of one answer go into one user message. */
  private fun anthropicMessages(messages: List<AgentMessage>) = JsonArray().apply {
    var results: JsonArray? = null
    for (message in messages) {
      if (message.role == AgentRole.TOOL) {
        val blocks = results ?: JsonArray().also { array ->
          results = array
          add(JsonObject().apply {
            addProperty("role", "user")
            add("content", array)
          })
        }
        blocks.add(JsonObject().apply {
          addProperty("type", "tool_result")
          addProperty("tool_use_id", message.callId)
          addProperty("content", message.text)
        })
        continue
      }
      results = null
      add(JsonObject().apply {
        if (message.role == AgentRole.USER) {
          addProperty("role", "user")
          if (message.images.isEmpty()) addProperty("content", message.text)
          else add("content", JsonArray().apply {
            message.images.forEach { image ->
              add(JsonObject().apply {
                addProperty("type", "image")
                add("source", JsonObject().apply {
                  addProperty("type", "base64")
                  addProperty("media_type", image.mediaType)
                  addProperty("data", image.base64)
                })
              })
            }
            add(JsonObject().apply {
              addProperty("type", "text")
              addProperty("text", message.text)
            })
          })
          return@apply
        }
        addProperty("role", "assistant")
        add("content", JsonArray().apply {
          if (message.text.isNotBlank()) add(JsonObject().apply {
            addProperty("type", "text")
            addProperty("text", message.text)
          })
          message.calls.forEach { call ->
            add(JsonObject().apply {
              addProperty("type", "tool_use")
              addProperty("id", call.id)
              addProperty("name", call.name)
              add("input", parseArguments(call.arguments) ?: JsonObject())
            })
          }
        })
      })
    }
  }

  private interface Reader {
    val done: Boolean
    fun accept(event: JsonObject)
    fun reply(): AgentReply
  }

  /**
   * Separates the `<think>` part of a text stream. Some models write their reasoning into the content in these
   * tags.
   */
  class ThinkSplitter(onText: (String) -> Unit, onThinking: (String) -> Unit) {
    private val splitter = TagSplitter("<think>", "</think>", onText, onThinking)
    fun accept(part: String) = splitter.accept(part)
    fun finish() = splitter.finish()
  }

  private class PartialCall(var id: String = "", var name: String = "", val arguments: StringBuilder = StringBuilder())

  private class OpenAiReader(onText: (String) -> Unit, private val onThinking: (String) -> Unit) : Reader {
    override var done = false
    private val text = StringBuilder()
    private val splitter = ThinkSplitter({
      text.append(it)
      onText(it)
    }, onThinking)
    private val calls = sortedMapOf<Int, PartialCall>()
    private var stopReason: String? = null

    private var finished = false
    private var promptTokens: Int? = null
    private var outputTokens: Int? = null
    private var usage: AgentCallUsage? = null

    override fun accept(event: JsonObject) {
      event.getAsJsonObject("error")?.let { throw AiException(it.string("message") ?: "The AI service stopped with an error") }
      event.get("usage")?.takeIf { it.isJsonObject }?.asJsonObject?.let { usage ->
        promptTokens = usage.int("prompt_tokens") ?: promptTokens
        outputTokens = usage.int("completion_tokens") ?: outputTokens
        if (usage.int("prompt_tokens") != null) this.usage = AgentCallUsage.openAi(usage)
      }
      // The token counts come with the last choice or in one more event, so the read waits for them or for [DONE].
      if (finished && promptTokens != null) done = true
      val choice = event.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject ?: return
      choice.string("finish_reason")?.let {
        stopReason = it
        finished = true
        if (promptTokens != null) done = true
      }
      val delta = choice.getAsJsonObject("delta") ?: choice.getAsJsonObject("message") ?: return
      // llama-server, vLLM and DeepSeek give the reasoning in reasoning_content, OpenRouter and Ollama in reasoning.
      (delta.string("reasoning_content") ?: delta.string("reasoning"))?.takeIf { it.isNotEmpty() }?.let(onThinking)
      delta.getAsJsonArray("tool_calls")?.forEachIndexed { position, element ->
        val part = element.asJsonObject
        val index = part.get("index")?.takeIf { it.isJsonPrimitive }?.asInt ?: position
        val call = calls.getOrPut(index) { PartialCall() }
        part.string("id")?.let { call.id = it }
        part.getAsJsonObject("function")?.let { function ->
          function.string("name")?.let { call.name += it }
          function.get("arguments")?.let { call.arguments.append(if (it.isJsonPrimitive) it.asString else it.toString()) }
        }
      }
      delta.string("content")?.let(splitter::accept)
    }

    override fun reply() = splitter.finish().let { AgentReply(
      text.toString(),
      calls.values.filter { it.name.isNotEmpty() }.mapIndexed { index, call ->
        AgentToolCall(call.id.ifEmpty { "call_$index" }, call.name, call.arguments.toString().ifBlank { "{}" })
      },
      stopReason,
      promptTokens,
      outputTokens,
      usage,
    ) }
  }

  private class AnthropicReader(private val onText: (String) -> Unit, private val onThinking: (String) -> Unit) : Reader {
    override var done = false
    private var promptTokens: Int? = null
    private var outputTokens: Int? = null
    private var usage: AgentCallUsage? = null
    private val text = StringBuilder()
    private val calls = sortedMapOf<Int, PartialCall>()
    private var stopReason: String? = null

    override fun accept(event: JsonObject) {
      val index = event.get("index")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
      when (event.string("type")) {
        "content_block_start" -> {
          val block = event.getAsJsonObject("content_block")
          if (block?.string("type") == "tool_use") calls[index] = PartialCall(block.string("id").orEmpty(), block.string("name").orEmpty())
        }
        "content_block_delta" -> {
          val delta = event.getAsJsonObject("delta") ?: return
          when (delta.string("type")) {
            "text_delta" -> {
              val part = delta.string("text").orEmpty()
              text.append(part)
              onText(part)
            }
            "thinking_delta" -> delta.string("thinking")?.let(onThinking)
            "input_json_delta" -> calls[index]?.arguments?.append(delta.string("partial_json").orEmpty())
          }
        }
        "message_start" -> event.getAsJsonObject("message")?.getAsJsonObject("usage")?.let { usage ->
          promptTokens = (usage.int("input_tokens") ?: 0) + (usage.int("cache_read_input_tokens") ?: 0) + (usage.int("cache_creation_input_tokens") ?: 0)
          outputTokens = usage.int("output_tokens")
          this.usage = AgentCallUsage.anthropic(usage, null)
        }
        "message_delta" -> {
          stopReason = event.getAsJsonObject("delta")?.string("stop_reason") ?: stopReason
          event.getAsJsonObject("usage")?.let { delta ->
            delta.int("output_tokens")?.let { outputTokens = it }
            usage = AgentCallUsage.anthropic(delta, usage)
          }
        }
        "message_stop" -> done = true
        "error" -> throw AiException(event.getAsJsonObject("error")?.string("message") ?: "The AI service stopped with an error")
      }
    }

    override fun reply(): AgentReply {
      if (stopReason == "refusal") throw AiException("The model declined to answer this request.")
      return AgentReply(text.toString(), calls.values.map { AgentToolCall(it.id, it.name, it.arguments.toString().ifBlank { "{}" }) }, stopReason, promptTokens, outputTokens, usage)
    }
  }

  companion object {
    val SUPPORTED = setOf(AiProvider.ANTHROPIC, AiProvider.OPENAI_COMPATIBLE)

    /** The retries of a model call when the connection closes before any text arrives. */
    private const val MAX_RETRIES = 2
    private const val RETRY_BACKOFF_MS = 500L

    private val TAGGED_CALL = Regex("<tool_call>\\s*(\\{.*?})\\s*</tool_call>", RegexOption.DOT_MATCHES_ALL)

    /**
     * Reads the calls that a model wrote as text, in the Hermes format `<tool_call>{"name": …, "arguments": …}</tool_call>`.
     * A server without a tool call template for the model gives the calls in this form.
     */
    fun textCalls(reply: AgentReply): AgentReply {
      val matches = TAGGED_CALL.findAll(reply.text).toList()
      if (matches.isEmpty()) return reply
      val calls = matches.mapIndexedNotNull { index, match ->
        val json = runCatching { JsonParser.parseString(match.groupValues[1]).asJsonObject }.getOrNull() ?: return@mapIndexedNotNull null
        val name = json.string("name") ?: return@mapIndexedNotNull null
        val arguments = json.get("arguments") ?: json.get("parameters")
        val text = when {
          arguments == null -> "{}"
          arguments.isJsonPrimitive -> arguments.asString
          else -> arguments.toString()
        }
        AgentToolCall("call_text_$index", name, text)
      }
      if (calls.isEmpty()) return reply
      return reply.copy(text = TAGGED_CALL.replace(reply.text, "").trim(), calls = calls)
    }

    /** The arguments as a JSON object, or null when the text is not a JSON object. */
    fun parseArguments(text: String): JsonObject? =
      runCatching { JsonParser.parseString(text.ifBlank { "{}" }) }.getOrNull()?.takeIf(JsonElement::isJsonObject)?.asJsonObject

    private fun JsonObject.string(name: String): String? = get(name)?.takeIf { it.isJsonPrimitive }?.asString

    private fun JsonObject.int(name: String): Int? = get(name)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asDouble.toInt() }.getOrNull() }
  }
}
