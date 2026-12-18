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

  val enabled: Boolean get() = provider != AiProvider.OFF

  val effectiveBaseUrl: String get() = baseUrl.ifEmpty { provider.defaultBaseUrl }.trimEnd('/')

  val effectiveModel: String get() = model.ifEmpty { provider.defaultModel }

  const val DEFAULT_MAX_TOKENS = 16_000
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
