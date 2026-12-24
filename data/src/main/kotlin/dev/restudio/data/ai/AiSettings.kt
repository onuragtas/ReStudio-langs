package dev.restudio.data.ai

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.ide.util.PropertiesComponent
import java.security.SecureRandom

/** The service that answers the AI requests. [OFF] turns off each AI feature of the plugin. */
enum class AiProvider(val defaultBaseUrl: String, val defaultModel: String) {
  OFF("", ""),
  ANTHROPIC("https://api.anthropic.com", "claude-opus-5-5"),

  /** A server with the OpenAI chat completions API, for example Ollama or LM Studio on this computer. */
  OPENAI_COMPATIBLE("http://localhost:11434/v1", "llama3.1"),

  /** The Claude Code program on this computer, with the login of the user. It needs no API key. */
  CLAUDE_CODE("", ""),

  /** A command of the user that reads the prompt from its input and writes the answer to its output. */
  COMMAND("", "");

  /** True when the provider runs a program and does not call a service. */
  val isCommand: Boolean get() = this == CLAUDE_CODE || this == COMMAND
}

/**
 * The AI settings of the IDE. The AI is off by default. The API key and the MCP token are not here: they are in the
 * IDE password safe ([AiSecrets]).
 */
object AiSettings {
  private const val PREFIX = "restudio.data.ai."

  private val properties: PropertiesComponent get() = PropertiesComponent.getInstance()

  var provider: AiProvider
    get() = properties.getValue(PREFIX + "provider")?.let { name -> AiProvider.entries.firstOrNull { it.name == name } } ?: AiProvider.OFF
    set(value) = properties.setValue(PREFIX + "provider", value.name, AiProvider.OFF.name)

  /** The base URL of the service. Empty means the default URL of [provider]. */
  var baseUrl: String
    get() = properties.getValue(PREFIX + "baseUrl").orEmpty()
    set(value) = properties.setValue(PREFIX + "baseUrl", value.trim(), "")

  /** The model name. Empty means the default model of [provider]. */
  var model: String
    get() = properties.getValue(PREFIX + "model").orEmpty()
    set(value) = properties.setValue(PREFIX + "model", value.trim(), "")

  /** The program of [AiProvider.CLAUDE_CODE] (empty means `claude`), or the command of [AiProvider.COMMAND]. */
  var command: String
    get() = properties.getValue(PREFIX + "command").orEmpty()
    set(value) = properties.setValue(PREFIX + "command", value.trim(), "")

  /** The prices of the model in US dollars for one million tokens, as the user typed them. Empty is no price. */
  var priceInput: String
    get() = properties.getValue(PREFIX + "price.input").orEmpty()
    set(value) = properties.setValue(PREFIX + "price.input", value.trim(), "")

  var priceCachedInput: String
    get() = properties.getValue(PREFIX + "price.cachedInput").orEmpty()
    set(value) = properties.setValue(PREFIX + "price.cachedInput", value.trim(), "")

  var priceCacheWrite: String
    get() = properties.getValue(PREFIX + "price.cacheWrite").orEmpty()
    set(value) = properties.setValue(PREFIX + "price.cacheWrite", value.trim(), "")

  var priceOutput: String
    get() = properties.getValue(PREFIX + "price.output").orEmpty()
    set(value) = properties.setValue(PREFIX + "price.output", value.trim(), "")

  /** The prices for the cost of the agent calls when the service does not give the cost. */
  val agentPrices: dev.restudio.data.ai.agent.AgentPrices
    get() = dev.restudio.data.ai.agent.AgentPrices(dev.restudio.data.ai.agent.AgentPrices.parse(priceInput),
                                                dev.restudio.data.ai.agent.AgentPrices.parse(priceOutput),
                                                dev.restudio.data.ai.agent.AgentPrices.parse(priceCachedInput),
                                                dev.restudio.data.ai.agent.AgentPrices.parse(priceCacheWrite))

  var maxTokens: Int
    get() = properties.getInt(PREFIX + "maxTokens", DEFAULT_MAX_TOKENS)
    set(value) = properties.setValue(PREFIX + "maxTokens", value, DEFAULT_MAX_TOKENS)

  /** True when the local MCP server runs. */
  var mcpEnabled: Boolean
    get() = properties.getBoolean(PREFIX + "mcp.enabled", false)
    set(value) = properties.setValue(PREFIX + "mcp.enabled", value, false)

  /** True when the MCP tool `run_query` can change data on a connection without write rules. */
  var mcpAllowWrites: Boolean
    get() = properties.getBoolean(PREFIX + "mcp.allowWrites", false)
    set(value) = properties.setValue(PREFIX + "mcp.allowWrites", value, false)

  /** True when the MCP server can read the Kubernetes pods and their logs with kubectl. */
  var mcpKubernetes: Boolean
    get() = properties.getBoolean(PREFIX + "mcp.kubernetes", true)
    set(value) = properties.setValue(PREFIX + "mcp.kubernetes", value, true)

  /** The port of the MCP server. 0 means that the server selects a random free port and keeps it here. */
  var mcpPort: Int
    get() = properties.getInt(PREFIX + "mcp.port", 0)
    set(value) = properties.setValue(PREFIX + "mcp.port", value, 0)

  /** The context size of the model in tokens. The agent removes old messages to stay in it. */
  var agentContextTokens: Int
    get() = properties.getInt(PREFIX + "agent.contextTokens", DEFAULT_AGENT_CONTEXT)
    set(value) = properties.setValue(PREFIX + "agent.contextTokens", value, DEFAULT_AGENT_CONTEXT)

  /** The most model calls of one task of the agent. */
  var agentMaxSteps: Int
    get() = properties.getInt(PREFIX + "agent.maxSteps", DEFAULT_AGENT_STEPS)
    set(value) = properties.setValue(PREFIX + "agent.maxSteps", value, DEFAULT_AGENT_STEPS)

  /** The commands that the agent runs without the approval of the user, one on each line. */
  var agentAllowedCommands: String
    get() = properties.getValue(PREFIX + "agent.allowedCommands") ?: DEFAULT_AGENT_COMMANDS
    set(value) = properties.setValue(PREFIX + "agent.allowedCommands", value.trim(), DEFAULT_AGENT_COMMANDS)

  /** True when the agent gets the database, log and cluster tools of the MCP server. */
  var agentDataTools: Boolean
    get() = properties.getBoolean(PREFIX + "agent.dataTools", false)
    set(value) = properties.setValue(PREFIX + "agent.dataTools", value, false)

  /** The SSH server of the tool run_remote, as `ssh` takes it. Empty means no run_remote tool. */
  var agentSshHost: String
    get() = properties.getValue(PREFIX + "agent.sshHost").orEmpty()
    set(value) = properties.setValue(PREFIX + "agent.sshHost", value.trim(), "")

  /** The folder of the commands on [agentSshHost]. Empty means the home folder. */
  var agentSshFolder: String
    get() = properties.getValue(PREFIX + "agent.sshFolder").orEmpty()
    set(value) = properties.setValue(PREFIX + "agent.sshFolder", value.trim(), "")

  /** The `reasoning_effort` of the agent requests to an OpenAI-compatible server. Empty sends none. */
  var agentReasoningEffort: String
    get() = properties.getValue(PREFIX + "agent.reasoningEffort").orEmpty()
    set(value) = properties.setValue(PREFIX + "agent.reasoningEffort", value.trim(), "")

  /** The `frequency_penalty` of the agent requests, as the user typed it. Empty or 0 sends none. */
  var agentFrequencyPenalty: String
    get() = properties.getValue(PREFIX + "agent.frequencyPenalty").orEmpty()
    set(value) = properties.setValue(PREFIX + "agent.frequencyPenalty", value.trim(), "")

  /** The `presence_penalty` of the agent requests, as the user typed it. Empty or 0 sends none. */
  var agentPresencePenalty: String
    get() = properties.getValue(PREFIX + "agent.presencePenalty").orEmpty()
    set(value) = properties.setValue(PREFIX + "agent.presencePenalty", value.trim(), "")

  /** Reads a penalty the user typed. A comma is a decimal point. An empty or wrong value is 0. */
  private fun penalty(text: String): Double = text.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0

  val agentFrequencyPenaltyValue: Double get() = penalty(agentFrequencyPenalty)
  val agentPresencePenaltyValue: Double get() = penalty(agentPresencePenalty)

  /** The search service of the agent tools web_search and web_fetch. OFF removes both tools. */
  var agentSearch: dev.restudio.data.ai.agent.AgentSearchProvider
    get() = properties.getValue(PREFIX + "agent.search")?.let { name -> dev.restudio.data.ai.agent.AgentSearchProvider.entries.firstOrNull { it.name == name } }
      ?: dev.restudio.data.ai.agent.AgentSearchProvider.DUCKDUCKGO
    set(value) = properties.setValue(PREFIX + "agent.search", value.name, dev.restudio.data.ai.agent.AgentSearchProvider.DUCKDUCKGO.name)

  /** The address of the SearXNG server, for example https://search.example.org. */
  /** The instructions of the user for each agent chat, in each project. The project files can add more. */
  var agentInstructions: String
    get() = properties.getValue(PREFIX + "agent.instructions").orEmpty()
    set(value) = properties.setValue(PREFIX + "agent.instructions", value.trim(), "")

  /** The MCP servers of the agent as JSON, in the "mcpServers" format of Claude Desktop and Cline. Empty means none. */
  var agentMcpServers: String
    get() = properties.getValue(PREFIX + "agent.mcp").orEmpty()
    set(value) = properties.setValue(PREFIX + "agent.mcp", value.trim(), "")

  var agentSearxngUrl: String
    get() = properties.getValue(PREFIX + "agent.searxng").orEmpty()
    set(value) = properties.setValue(PREFIX + "agent.searxng", value.trim(), "")

  /** The approval mode of the agent panel. */
  var agentMode: dev.restudio.data.ai.agent.AgentMode
    get() = properties.getValue(PREFIX + "agent.mode")?.let { name -> dev.restudio.data.ai.agent.AgentMode.entries.firstOrNull { it.name == name } }
      ?: dev.restudio.data.ai.agent.AgentMode.ASK
    set(value) = properties.setValue(PREFIX + "agent.mode", value.name, dev.restudio.data.ai.agent.AgentMode.ASK.name)

  /** True when the editor shows the completions of the local model. */
  var completionEnabled: Boolean
    get() = properties.getBoolean(PREFIX + "completion.enabled", false)
    set(value) = properties.setValue(PREFIX + "completion.enabled", value, false)

  /** The server of the code completion. Empty means the server of the OpenAI-compatible provider. */
  var completionBaseUrl: String
    get() = properties.getValue(PREFIX + "completion.baseUrl").orEmpty()
    set(value) {
      properties.setValue(PREFIX + "completion.baseUrl", value.trim(), "")
      AiCompletionClient.reset()
    }

  /** The model of the code completion. Empty means the model of the provider, or the model that the server has. */
  var completionModel: String
    get() = properties.getValue(PREFIX + "completion.model").orEmpty()
    set(value) = properties.setValue(PREFIX + "completion.model", value.trim(), "")

  /** The time after the last key before the completion request, in milliseconds. */
  var completionDelay: Int
    get() = properties.getInt(PREFIX + "completion.delay", DEFAULT_COMPLETION_DELAY)
    set(value) = properties.setValue(PREFIX + "completion.delay", value, DEFAULT_COMPLETION_DELAY)

  /** True when the completion is on and has a server. */
  val completionAvailable: Boolean
    get() = completionEnabled && (completionBaseUrl.isNotEmpty() || provider == AiProvider.OPENAI_COMPATIBLE)

  /** The client of the code completion. It reads the API key from the password safe, so do not call it on the EDT. */
  fun completionClient(): AiCompletionClient {
    val own = completionBaseUrl.isNotEmpty()
    return AiCompletionClient(
      if (own) completionBaseUrl else effectiveBaseUrl,
      completionModel.ifEmpty { if (own) "" else effectiveModel },
      if (own) null else AiSecrets.apiKey,
    )
  }

  val agentAllowedCommandList: List<String> get() = agentAllowedCommands.lines().map { it.trim() }.filter { it.isNotEmpty() }

  val enabled: Boolean get() = provider != AiProvider.OFF

  val effectiveBaseUrl: String get() = baseUrl.ifEmpty { provider.defaultBaseUrl }.trimEnd('/')

  val effectiveModel: String get() = model.ifEmpty { provider.defaultModel }

  const val DEFAULT_MAX_TOKENS = 16_000
  const val DEFAULT_AGENT_CONTEXT = 32_768
  const val DEFAULT_COMPLETION_DELAY = 300
  const val DEFAULT_AGENT_STEPS = 40
  const val DEFAULT_AGENT_COMMANDS = "git status\ngit diff\ngit log\nls\npwd"
}

/** The secrets of the AI features, in the IDE password safe. The calls block, so do not call them on the EDT. */
object AiSecrets {
  private val keyAttributes = CredentialAttributes(generateServiceName("ReStudio Data AI", "apiKey"))
  private val tokenAttributes = CredentialAttributes(generateServiceName("ReStudio Data AI", "mcpToken"))

  var apiKey: String?
    get() = PasswordSafe.instance.getPassword(keyAttributes)
    set(value) = PasswordSafe.instance.set(keyAttributes, value?.takeIf { it.isNotEmpty() }?.let { Credentials(null, it) })

  /** The bearer token of the MCP server. The first call makes a random token. */
  val mcpToken: String
    get() = PasswordSafe.instance.getPassword(tokenAttributes) ?: newMcpToken()

  /** Makes and keeps a new random MCP token. The clients with the old token cannot connect after this call. */
  fun newMcpToken(): String {
    val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
    val token = bytes.joinToString("") { "%02x".format(it) }
    PasswordSafe.instance.set(tokenAttributes, Credentials(null, token))
    return token
  }
}
