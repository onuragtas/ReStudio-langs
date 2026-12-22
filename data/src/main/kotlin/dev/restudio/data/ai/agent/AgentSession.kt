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

  /** The session put the old turns into a summary, so the conversation fits into the context. */
  fun onSummary(text: String) = Unit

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
  /** The prices of the settings, for the cost of a call when the service does not give it. */
  val prices: AgentPrices = AgentPrices(),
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

  /** The model calls, the tokens and the cost of this chat. */
  @Volatile
  var usage: AgentUsageTotals = AgentUsageTotals()
    private set

  @Volatile
  private var prices = AgentPrices()

  /** Puts back the usage of a saved chat. */
  fun restoreUsage(totals: AgentUsageTotals) {
    usage = totals
  }

  private fun record(reply: AgentReply) {
    reply.usage?.let { usage = usage.plus(it, prices) }
  }

  fun clear() {
    synchronized(history) { history.clear() }
    usage = AgentUsageTotals()
  }

  /** Puts back a saved conversation. The context use is an estimate until the next answer of the service. */
  fun restore(messages: List<AgentMessage>) = synchronized(history) {
    history.clear()
    history.addAll(messages)
    usedTokens = scaled(history.sumOf(::estimate))
    countedTokens = false
  }

  /**
   * Runs the task. A null [task] continues the conversation as it is, for example after an error. The call blocks
   * until the model ends, so do not call it on the EDT.
   */
  fun run(setup: AgentSetup, task: String?, listener: AgentListener, cancelled: () -> Boolean = { false }, images: List<AgentImage> = emptyList()) {
    val (chat, tools, system, maxSteps) = setup
    prices = setup.prices
    if (task != null) add(AgentMessage(AgentRole.USER, task, images = images))
    val definitions = tools.definitions()
    val fixed = estimate(system) + estimate(definitions.joinToString { it.name + it.description + it.schema })
    for (step in 1..maxSteps) {
      trim(fixed, setup.contextTokens - setup.answerTokens, listener, chat, cancelled)
      val estimated = usedTokens
      val reply = chat.send(system, messages, definitions, cancelled, listener::onText, listener::onThinking)
      count(reply, estimated)
      record(reply)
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

  /**
   * Puts all turns into one summary. The next task starts with the summary, so the conversation uses less context.
   * Gives false when the conversation has nothing to summarize.
   */
  fun compact(setup: AgentSetup, listener: AgentListener, cancelled: () -> Boolean = { false }): Boolean {
    val old = messages
    if (old.none { it.role == AgentRole.ASSISTANT }) return false
    prices = setup.prices
    val summary = summarize(setup.chat, old, summaryChars(setup.contextTokens - setup.answerTokens), cancelled, ::record)
    synchronized(history) {
      history.clear()
      history.add(AgentMessage(AgentRole.USER, SUMMARY_PREFIX + summary))
      history.add(AgentMessage(AgentRole.ASSISTANT, SUMMARY_ANSWER))
    }
    usedTokens = scaled(history.sumOf(::estimate))
    countedTokens = false
    listener.onSummary(summary)
    return true
  }

  /** The most characters of the conversation that go to the summary request. */
  private fun summaryChars(room: Int): Int = ((room / tokenFactor) * 4 * 0.7).toInt().coerceAtLeast(4_000)

  /**
   * Makes the conversation fit into the context. [fixed] is the size of the system prompt and the tools. First the
   * old tool outputs go. When that is not enough, the model puts the old turns into a summary. When the summary fails,
   * the old turns go.
   */
  private fun trim(fixed: Int, room: Int, listener: AgentListener, chat: AgentChat? = null, cancelled: () -> Boolean = { false }) {
    if (trimOutputs(fixed, room, listener) || chat == null) return
    val (old, current) = synchronized(history) {
      val start = history.indexOfLast { it.role == AgentRole.USER }
      if (start <= 0) return@synchronized null to -1
      history.subList(0, start).toList() to start
    }
    if (old == null) {
      dropTurns(fixed, room, listener)
      return
    }
    val summary = try {
      summarize(chat, old, summaryChars(room - scaled(fixed)), cancelled, ::record)
    }
    catch (e: java.util.concurrent.CancellationException) {
      throw e
    }
    catch (_: Exception) {
      null
    }
    if (summary != null) synchronized(history) {
      // The summary goes into the user message of the current turn, so the roles still alternate.
      val task = history[current]
      repeat(current) { history.removeAt(0) }
      history[0] = task.copy(text = SUMMARY_PREFIX + summary + "\n\n" + SUMMARY_TASK + task.text)
      usedTokens = scaled(history.sumOf(::estimate)) + scaled(fixed)
      countedTokens = false
      listener.onSummary(summary)
    }
    dropTurns(fixed, room, listener)
  }

  /** Replaces old tool outputs with a note. Gives true when the conversation fits now. */
  private fun trimOutputs(fixed: Int, room: Int, listener: AgentListener): Boolean = synchronized(history) {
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
    usedTokens = size + scaled(fixed)
    countedTokens = false
    if (trimmed) listener.onContextTrimmed(usedTokens)
    size <= budget
  }

  /** Removes the oldest turns until the conversation fits. */
  private fun dropTurns(fixed: Int, room: Int, listener: AgentListener) = synchronized(history) {
    val budget = (room - scaled(fixed)).coerceAtLeast(MIN_BUDGET)
    var size = scaled(history.sumOf(::estimate))
    var trimmed = false
    // The oldest turns go. A turn starts with a user message, so a tool result never loses its call.
    while (size > budget) {
      val next = history.withIndex().indexOfFirst { (i, message) -> i > 0 && message.role == AgentRole.USER }
      if (next <= 0 || next >= history.size - 1) break
      repeat(next) { history.removeAt(0) }
      size = scaled(history.sumOf(::estimate))
      trimmed = true
    }
    if (trimmed) {
      usedTokens = size + scaled(fixed)
      countedTokens = false
      listener.onContextTrimmed(usedTokens)
    }
  }

  companion object {
    const val SUMMARY_PREFIX = "[Summary of the earlier conversation]\n"
    const val SUMMARY_TASK = "[The new task]\n"
    const val SUMMARY_ANSWER = "I have the summary of the earlier conversation. What is the next task?"
    private const val SUMMARY_SYSTEM = "You summarize the conversation of a coding agent with a user, so the agent can continue the work " +
      "with less context. Write a short summary in the language of the user. Keep: the goals of the user, the decisions, " +
      "the files that the agent read or changed and what changed in them, the commands and their important results, " +
      "the errors, and the work that is still open. Do not call tools. Do not add a greeting."
    private const val MAX_TOOL_CHARS = 1_500

    /** Asks the model for a summary of [messages]. The text of the conversation is cut at [maxChars]. */
    fun summarize(chat: AgentChat, messages: List<AgentMessage>, maxChars: Int, cancelled: () -> Boolean = { false },
                  onReply: (AgentReply) -> Unit = {}): String {
      val text = messages.joinToString("\n\n") { message ->
        when (message.role) {
          AgentRole.USER -> "User: " + message.text
          AgentRole.ASSISTANT -> "Agent: " + message.text + message.calls.joinToString("") { "\n[Tool call ${it.name} ${it.arguments.take(300)}]" }
          AgentRole.TOOL -> "[Result of ${message.toolName}] " + message.text.let { if (it.length > MAX_TOOL_CHARS) it.take(MAX_TOOL_CHARS) + " [cut]" else it }
        }
      }
      val shown = if (text.length <= maxChars) text else text.take(maxChars / 4) + "\n\n[The middle part is cut.]\n\n" + text.takeLast(maxChars - maxChars / 4)
      val request = listOf(AgentMessage(AgentRole.USER, "Summarize this conversation:\n\n$shown"))
      val summary = chat.send(SUMMARY_SYSTEM, request, emptyList(), cancelled).also(onReply).text.trim()
      if (summary.isEmpty()) throw AgentToolError("The model gave no summary.")
      return summary
    }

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

    /**
     * The system prompt. [model] is the model of the settings. A model can take the name of another model from its
     * training data, so the prompt gives its real name.
     */
    fun systemPrompt(root: String, os: String, extra: String = "", model: String = ""): String = buildString {
      append("You are a coding agent in the ReStudio IDE. You work in the project at ").append(root).append(" on ").append(os).append(".\n")
      if (model.isNotBlank()) {
        append("The model of this agent is ").append(model.trim()).append(". When the user asks who you are or which model answers, ")
        append("say this name. Do not say that you are another model or another assistant.\n")
      }
      append("Use the tools to look at the project and to change it. Do not guess the content of a file: read it.\n")
      append("To change a file, use edit_file with an exact, unique old_text. Keep each change small.\n")
      append("Use run_command for builds, tests and git, or run_configuration for a run configuration of the IDE. The user must accept changes and commands.\n")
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
