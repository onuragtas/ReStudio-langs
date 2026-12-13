package dev.restudio.data

import com.intellij.openapi.util.SystemInfo
import dev.restudio.data.ai.AiCommand
import dev.restudio.data.ai.AiEndpoint
import dev.restudio.data.ai.AiException
import dev.restudio.data.ai.AiProvider
import dev.restudio.data.ai.AiRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CancellationException

/** The AI providers that run a command-line tool. A shell script takes the place of the tool. */
class AiCommandTest {
  @get:Rule
  val folder = TemporaryFolder()
  private val request = AiRequest("Write SQL.", "Schema: orders(id). Count the orders.")

  @Before
  fun posixOnly() = assumeFalse(SystemInfo.isWindows)

  private fun script(body: String): File = File(folder.root, "tool").also {
    it.writeText("#!/bin/sh\n$body\n")
    it.setExecutable(true)
  }

  private fun command(provider: AiProvider, command: String, model: String = "") =
    AiCommand(AiEndpoint(provider, "", model, null, 1000, command), mapOf("PATH" to "/usr/bin:/bin", "CLAUDECODE" to "1"))

  private fun error(block: () -> Unit): String {
    try {
      block()
    }
    catch (e: AiException) {
      return e.message!!
    }
    fail("An AiException is expected")
    error("unreachable")
  }

  @Test
  fun claudeCodeStreamsTheAnswer() {
    val dir = folder.root.path
    val tool = script("""
      cat > "$dir/input"
      printf '%s\n' "${'$'}@" > "$dir/arguments"
      printf '%s' "${'$'}CLAUDECODE" > "$dir/nested"
      echo '{"type":"system","subtype":"init"}'
      echo '{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"SELECT "}}}'
      echo '{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"thinking_delta","thinking":"no"}}}'
      echo '{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"1"}}}'
      echo '{"type":"result","is_error":false,"result":"SELECT 1"}'
    """.trimIndent())
    val parts = mutableListOf<String>()
    assertEquals("SELECT 1", command(AiProvider.CLAUDE_CODE, tool.path, "sonnet").complete(request, { false }, parts::add))
    assertEquals(listOf("SELECT ", "1"), parts)
    assertEquals(request.user, File(dir, "input").readText())
    assertEquals("", File(dir, "nested").readText())
    val arguments = File(dir, "arguments").readLines()
    // The empty value turns off each built-in tool.
    assertEquals("", arguments[arguments.indexOf("--tools") + 1])
    assertEquals("", arguments[arguments.indexOf("--setting-sources") + 1])
    assertEquals("sonnet", arguments[arguments.indexOf("--model") + 1])
    assertTrue("--strict-mcp-config" in arguments)
    // Other users of the computer can see the arguments, so the schema is not there.
    assertFalse(arguments.any { "orders" in it })
  }

  @Test
  fun claudeCodeErrorIsShown() {
    val tool = script("""cat > /dev/null; echo '{"type":"result","is_error":true,"result":"Not logged in"}'; exit 1""")
    assertEquals("Claude Code: Not logged in", error { command(AiProvider.CLAUDE_CODE, tool.path).complete(request, { false }) {} })
  }

  @Test
  fun commandReadsThePromptAndWritesTheAnswer() {
    val tool = script("""echo "${'$'}1"; cat""")
    val answer = command(AiProvider.COMMAND, "\"${tool.path}\" \"two words\"").complete(request, { false }) {}
    assertEquals("two words\n${request.system}\n\n${request.user}", answer)
  }

  @Test
  fun failedCommandShowsItsErrorOutput() {
    val message = error { command(AiProvider.COMMAND, script("echo 'no quota' >&2; exit 3").path).complete(request, { false }) {} }
    assertTrue(message, "exit code 3" in message && "no quota" in message)
  }

  @Test
  fun missingCommandIsAnError() {
    assertTrue("Cannot find" in error { command(AiProvider.COMMAND, "restudio-no-such-tool").complete(request, { false }) {} })
    assertTrue("is empty" in error { command(AiProvider.COMMAND, " ").complete(request, { false }) {} })
  }

  @Test(timeout = 20_000)
  fun cancelStopsTheCommand() {
    val start = System.nanoTime()
    try {
      command(AiProvider.COMMAND, script("sleep 60").path).complete(request, { System.nanoTime() - start > 500_000_000 }) {}
      fail("The cancel is expected")
    }
    catch (_: CancellationException) {
    }
  }
}
