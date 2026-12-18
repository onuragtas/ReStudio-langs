package dev.restudio.data

import dev.restudio.data.ai.AiEndpoint
import dev.restudio.data.ai.AiProvider
import dev.restudio.data.ai.agent.AgentChat
import dev.restudio.data.ai.agent.AgentHost
import dev.restudio.data.ai.agent.AgentListener
import dev.restudio.data.ai.agent.AgentSession
import dev.restudio.data.ai.agent.AgentSetup
import dev.restudio.data.ai.agent.AgentToolCall
import dev.restudio.data.ai.agent.AgentToolResult
import dev.restudio.data.ai.agent.AgentTools
import junit.framework.TestCase
import java.nio.file.Files
import java.nio.file.Path

/**
 * The agent with a real model on an OpenAI-compatible server, for example `llama-server --jinja`. It runs only with
 * `-Prestudio.agent.llm=<base URL>`. A small model can fail a task, so the test checks the result, not the steps.
 */
class AgentLiveTest : TestCase() {
  private val baseUrl = System.getProperty("restudio.agent.llm").orEmpty()
  private lateinit var root: Path

  override fun setUp() {
    super.setUp()
    root = Files.createTempDirectory("agent-live")
    Files.createDirectories(root.resolve("src"))
    Files.writeString(root.resolve("src/Greeting.kt"), "fun greeting(): String {\n  return \"Helo, world\"\n}\n")
  }

  override fun tearDown() {
    root.toFile().deleteRecursively()
    super.tearDown()
  }

  private fun session(task: String): List<String> {
    val steps = mutableListOf<String>()
    val host = object : AgentHost {
      override fun approveEdit(path: Path, before: String?, after: String) = true
      override fun approveCommand(command: String) = true
    }
    val endpoint = AiEndpoint(AiProvider.OPENAI_COMPATIBLE, baseUrl, System.getProperty("restudio.agent.model").orEmpty().ifEmpty { "local" }, null, 1_024)
    val setup = AgentSetup(
      AgentChat(endpoint), AgentTools(root, host), AgentSession.systemPrompt(root.toString(), System.getProperty("os.name")),
      12, 16_384, 1_024,
    )
    AgentSession().run(setup, task, object : AgentListener {
      override fun onToolCall(call: AgentToolCall) {
        steps.add("${call.name} ${call.arguments}")
      }

      override fun onToolResult(call: AgentToolCall, result: AgentToolResult) {
        steps.add("  -> " + result.text.lines().first())
      }
    })
    println(steps.joinToString("\n"))
    return steps
  }

  fun `test the model fixes a typo with the tools`() {
    if (baseUrl.isEmpty()) return
    val steps = session("The file src/Greeting.kt has a typo: \"Helo\". Fix it to \"Hello\".")
    assertTrue(steps.joinToString("\n"), Files.readString(root.resolve("src/Greeting.kt")).contains("\"Hello, world\""))
  }

  fun `test the model runs a command`() {
    if (baseUrl.isEmpty()) return
    val steps = session("Run the command \"ls src\" and tell me the file names.")
    assertTrue(steps.joinToString("\n"), steps.any { it.startsWith("run_command") && it.contains("ls") })
  }
}
