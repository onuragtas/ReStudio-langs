package dev.restudio.data.ai.agent

/** Gets the events of [AgentSession.run]. The session calls it on its background thread. */
interface AgentListener {
  /** A part of the text of the model while it arrives. */
  fun onText(text: String) = Unit

  /** A part of the reasoning of the model while it arrives. */
  fun onThinking(text: String) = Unit

  /** The model ended one answer. */
  fun onAnswer(reply: AgentReply) = Unit

  fun onToolCall(call: AgentToolCall) = Unit

  fun onToolResult(call: AgentToolCall, result: AgentToolResult) = Unit

  /** The session removed old tool outputs or old messages to stay in the context size. */
  fun onContextTrimmed(tokens: Int) = Unit

  /** The task used all steps. */
  fun onStepLimit(steps: Int) = Unit
}

/**
 * One conversation of the coding agent. [run] sends the task of the user, runs the tool calls of the model, and
 * sends the results back until the model answers without a tool call or the steps end.
 *
 * Local models have a small context. Before each request, the session estimates the tokens with 4 characters for
 * one token. When the conversation is larger than the context size less the answer tokens, it first replaces the
 * old tool outputs with a short note, then it removes the oldest turns.
 */
/** The model, the tools and the limits of one run. The IDE makes a new setup for each task, so a settings change applies. */
data class AgentSetup(
  val chat: AgentChat,
  val tools: AgentTools,
  val system: String,
  val maxSteps: Int,
  val contextTokens: Int,
  val answerTokens: Int,
)

class AgentSession {
  private val history = mutableListOf<AgentMessage>()

  val messages: List<AgentMessage> get() = synchronized(history) { history.toList() }

  /** The tokens of the last request: the count of the service when it tells it, else the estimate. */
  @Volatile
  var usedTokens: Int = 0
    private set

  /** True when [usedTokens] is the count of the service. */
  @Volatile
  var countedTokens: Boolean = false
    private set

  /**
   * The real tokens of the service for one estimated token. Code and many languages need more tokens than the
   * estimate, so the trim of the context uses this factor after the first answer.
   */
  @Volatile
  var tokenFactor: Double = 1.0
    private set

  fun clear() = synchronized(history) { history.clear() }

  /** Puts back a saved conversation. */
  fun restore(messages: List<AgentMessage>) = synchronized(history) {
    history.clear()
    history.addAll(messages)
  }

  /**
   * Runs the task. A null [task] continues the conversation as it is, for example after an error. The call blocks
   * until the model ends, so do not call it on the EDT.
   */
  fun run(setup: AgentSetup, task: String?, listener: AgentListener, cancelled: () -> Boolean = { false }, images: List<AgentImage> = emptyList()) {
    val (chat, tools, system, maxSteps) = setup
    if (task != null) add(AgentMessage(AgentRole.USER, task, images = images))
    val definitions = tools.definitions()
    val fixed = estimate(system) + estimate(definitions.joinToString { it.name + it.description + it.schema })
    for (step in 1..maxSteps) {
      trim(fixed, setup.contextTokens - setup.answerTokens, listener)
      val estimated = usedTokens
      val reply = chat.send(system, messages, definitions, cancelled, listener::onText, listener::onThinking)
      count(reply, estimated)
      add(AgentMessage(AgentRole.ASSISTANT, reply.text, reply.calls))
      listener.onAnswer(reply)
      if (reply.calls.isEmpty()) return
      for (call in reply.calls) {
        if (cancelled()) throw java.util.concurrent.CancellationException()
        listener.onToolCall(call)
        val result = tools.call(call)
        add(AgentMessage(AgentRole.TOOL, result.text, callId = call.id, toolName = call.name))
        listener.onToolResult(call, result)
        if (cancelled()) throw java.util.concurrent.CancellationException()
      }
    }
    listener.onStepLimit(maxSteps)
  }

  private fun add(message: AgentMessage) = synchronized(history) { history.add(message) }

  /** Takes the token counts of the service, when it gives them, and learns the factor of the estimate from them. */
  private fun count(reply: AgentReply, estimated: Int) {
    val prompt = reply.promptTokens ?: return
    if (prompt > 0 && estimated > 0) tokenFactor = (prompt.toDouble() * tokenFactor / estimated).coerceIn(MIN_FACTOR, MAX_FACTOR)
    usedTokens = prompt + (reply.outputTokens ?: 0)
    countedTokens = true
  }

  private fun scaled(tokens: Int): Int = (tokens * tokenFactor).toInt()

  /** Makes the conversation fit into the context. [fixed] is the size of the system prompt and the tools. */
  private fun trim(fixed: Int, room: Int, listener: AgentListener) = synchronized(history) {
    val budget = (room - scaled(fixed)).coerceAtLeast(MIN_BUDGET)
    var size = scaled(history.sumOf(::estimate))
    var trimmed = false
    // The last answer and its tool results stay complete: the model needs them for the next step.
    val keep = history.indexOfLast { it.role == AgentRole.ASSISTANT }.coerceAtLeast(0)
    var index = 0
    while (size > budget && index < keep) {
      val message = history[index]
      if (message.role == AgentRole.TOOL && message.text.length > REMOVED.length * 2) {
        history[index] = message.copy(text = REMOVED)
        size = scaled(history.sumOf(::estimate))
        trimmed = true
      }
      index++
    }
    // Then the oldest turns go. A turn starts with a user message, so a tool result never loses its call.
    while (size > budget) {
      val next = history.withIndex().indexOfFirst { (i, message) -> i > 0 && message.role == AgentRole.USER }
      if (next <= 0 || next >= history.size - 1) break
      repeat(next) { history.removeAt(0) }
      size = scaled(history.sumOf(::estimate))
      trimmed = true
    }
    usedTokens = size + scaled(fixed)
    countedTokens = false
    if (trimmed) listener.onContextTrimmed(usedTokens)
  }

  companion object {
    const val REMOVED = "[The output was removed to save context. Run the tool again when you need it.]"
    private const val MIN_BUDGET = 1_000

    private const val MIN_FACTOR = 0.5
    private const val MAX_FACTOR = 4.0

    fun estimate(text: String): Int = text.length / 4 + 1

    /** The tokens of one image. Models need about 500 to 1,600 tokens for one image. */
    const val IMAGE_TOKENS = 1_200

    fun estimate(message: AgentMessage): Int = estimate(message.text) + message.calls.sumOf { estimate(it.name + it.arguments) } + 4 +
                                               message.images.size * IMAGE_TOKENS

    /** The system prompt. It is short, because local models follow a long prompt badly. */
    /** The rule of the plan mode for the system prompt. */
    const val PLAN_RULES = "Plan mode: you cannot change files or run commands. Read the code, then give a short, numbered plan " +
      "with the files and the changes. The user switches to another mode to apply the plan."

    fun systemPrompt(root: String, os: String, extra: String = ""): String = buildString {
      append("You are a coding agent in the ReStudio IDE. You work in the project at ").append(root).append(" on ").append(os).append(".\n")
      append("Use the tools to look at the project and to change it. Do not guess the content of a file: read it.\n")
      append("To change a file, use edit_file with an exact, unique old_text. Keep each change small.\n")
      append("Use run_command for builds, tests and git. The user must accept changes and commands.\n")
      append("When the task is done, stop calling tools and give a short summary of what you did.\n")
      append("Answer in the language of the user.")
      if (extra.isNotBlank()) append("\n\n").append(extra.trim())
    }

    /** The instructions of the user from the settings, for the system prompt. Empty when the user has none. */
    fun userInstructions(text: String): String {
      val trimmed = text.trim()
      if (trimmed.isEmpty()) return ""
      val shown = if (trimmed.length > MAX_INSTRUCTIONS) trimmed.take(MAX_INSTRUCTIONS) + "\n[The rest of the instructions is cut.]" else trimmed
      return "The user has these instructions for each task. Follow them.\n\n$shown"
    }

    /** The files with the rules of a project, in this order. */
    val INSTRUCTION_FILES = listOf(".restudio/agent.md", "AGENTS.md", "CLAUDE.md", ".github/copilot-instructions.md", ".clinerules")

    /** All instruction files together are cut at this size, so they do not fill a small context. */
    const val MAX_INSTRUCTIONS = 12_000

    /** The rules of the project from its instruction files, for the system prompt. Empty when the project has none. */
    fun projectInstructions(root: java.nio.file.Path): String {
      val parts = INSTRUCTION_FILES.mapNotNull { name ->
        val file = root.resolve(name)
        if (!java.nio.file.Files.isRegularFile(file)) return@mapNotNull null
        val text = runCatching { java.nio.file.Files.readString(file) }.getOrNull()?.trim().orEmpty()
        if (text.isEmpty()) null else "From $name:\n$text"
      }
      if (parts.isEmpty()) return ""
      val text = parts.joinToString("\n\n")
      val shown = if (text.length > MAX_INSTRUCTIONS) text.take(MAX_INSTRUCTIONS) + "\n[The rest of the instructions is cut.]" else text
      return "The project has these instructions. Follow them.\n\n$shown"
    }
  }
}
