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
)

/** A tool that the model can call. [schema] is the JSON schema of the arguments. */
data class AgentTool(val name: String, val description: String, val schema: JsonObject)

/** The answer of one model call: the text and the tool calls. */
data class AgentReply(val text: String, val calls: List<AgentToolCall>, val stopReason: String?)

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
    val parser = if (endpoint.provider == AiProvider.ANTHROPIC) AnthropicReader(onText, onThinking) else OpenAiReader(onText, onThinking)
    client.stream(body(system, messages, tools)).use { lines ->
      for (line in lines.iterator()) {
        if (cancelled()) throw CancellationException()
        if (!line.startsWith("data:")) continue
        val data = line.removePrefix("data:").trim()
        if (data.isEmpty()) continue
        if (data == "[DONE]") break
        parser.accept(JsonParser.parseString(data).asJsonObject)
        if (parser.done) break
      }
    }
    val reply = parser.reply()
    return if (reply.calls.isEmpty()) textCalls(reply) else reply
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
            addProperty("content", message.text)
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
          addProperty("content", message.text)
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
   * tags. A tag can arrive in two parts, so the end of the text waits until the next part.
   */
  class ThinkSplitter(private val onText: (String) -> Unit, private val onThinking: (String) -> Unit) {
    private var inside = false
    private val pending = StringBuilder()

    fun accept(part: String) {
      pending.append(part)
      drain(end = false)
    }

    fun finish() = drain(end = true)

    private fun drain(end: Boolean) {
      while (true) {
        val tag = if (inside) "</think>" else "<think>"
        val index = pending.indexOf(tag)
        if (index >= 0) {
          emit(pending.substring(0, index))
          pending.delete(0, index + tag.length)
          inside = !inside
          continue
        }
        val keep = if (end) 0 else (tag.length - 1 downTo 1).firstOrNull { pending.endsWith(tag.substring(0, it)) } ?: 0
        emit(pending.substring(0, pending.length - keep))
        pending.delete(0, pending.length - keep)
        return
      }
    }

    private fun emit(text: String) {
      if (text.isEmpty()) return
      if (inside) onThinking(text) else onText(text)
    }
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

    override fun accept(event: JsonObject) {
      event.getAsJsonObject("error")?.let { throw AiException(it.string("message") ?: "The AI service stopped with an error") }
      val choice = event.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject ?: return
      choice.string("finish_reason")?.let {
        stopReason = it
        done = true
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
    ) }
  }

  private class AnthropicReader(private val onText: (String) -> Unit, private val onThinking: (String) -> Unit) : Reader {
    override var done = false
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
        "message_delta" -> stopReason = event.getAsJsonObject("delta")?.string("stop_reason") ?: stopReason
        "message_stop" -> done = true
        "error" -> throw AiException(event.getAsJsonObject("error")?.string("message") ?: "The AI service stopped with an error")
      }
    }

    override fun reply(): AgentReply {
      if (stopReason == "refusal") throw AiException("The model declined to answer this request.")
      return AgentReply(text.toString(), calls.values.map { AgentToolCall(it.id, it.name, it.arguments.toString().ifBlank { "{}" }) }, stopReason)
    }
  }

  companion object {
    val SUPPORTED = setOf(AiProvider.ANTHROPIC, AiProvider.OPENAI_COMPATIBLE)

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
      return AgentReply(TAGGED_CALL.replace(reply.text, "").trim(), calls, reply.stopReason)
    }

    /** The arguments as a JSON object, or null when the text is not a JSON object. */
    fun parseArguments(text: String): JsonObject? =
      runCatching { JsonParser.parseString(text.ifBlank { "{}" }) }.getOrNull()?.takeIf(JsonElement::isJsonObject)?.asJsonObject

    private fun JsonObject.string(name: String): String? = get(name)?.takeIf { it.isJsonPrimitive }?.asString
  }
}
