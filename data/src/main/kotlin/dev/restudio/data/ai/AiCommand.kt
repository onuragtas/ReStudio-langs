package dev.restudio.data.ai

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.EnvironmentUtil
import com.intellij.util.execution.ParametersListUtil
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Answers an AI request with a command-line tool on this computer, so the user needs no API key.
 *
 * [AiProvider.CLAUDE_CODE] runs Claude Code with the login of the user. It gets no tools, no MCP servers and no settings,
 * and it runs in an empty folder. Thus it answers only from the prompt. [AiProvider.COMMAND] runs the command of the user.
 * That command reads the prompt from its input and writes the answer to its output.
 */
internal class AiCommand(
  private val endpoint: AiEndpoint,
  private val environment: Map<String, String> = EnvironmentUtil.getEnvironmentMap(),
  private val timeout: Duration = Duration.ofMinutes(10),
) {
  /** Runs the tool and gives the full answer. The contract is the same as for [AiClient.complete]. */
  fun complete(request: AiRequest, cancelled: () -> Boolean, onText: (String) -> Unit): String {
    val claude = endpoint.provider == AiProvider.CLAUDE_CODE
    val arguments = arguments(request)
    // Other users of this computer can see the arguments of a process. Thus the schema goes through the input.
    val input = if (claude) request.user else request.system + "\n\n" + request.user
    val folder = Files.createTempDirectory("restudio-ai")
    try {
      val process = start(arguments, folder)
      val end = System.nanoTime() + timeout.toNanos()
      thread(isDaemon = true, name = "ReStudio AI input") {
        runCatching { process.outputStream.use { it.write(input.toByteArray()) } }
      }
      val errors = StringBuffer()
      val errorReader = thread(isDaemon = true, name = "ReStudio AI errors") {
        runCatching { process.errorStream.bufferedReader().forEachLine { if (errors.length < MAX_ERROR) errors.append(it).append('\n') } }
      }
      // The read of the output blocks. This thread stops the process, and then the read ends.
      thread(isDaemon = true, name = "ReStudio AI watch") {
        while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
          if (cancelled() || System.nanoTime() > end) kill(process)
        }
      }
      val answer = try {
        if (claude) readClaude(process.inputStream, onText) else readText(process.inputStream, onText)
      }
      catch (e: IOException) {
        if (e is AiException) throw e
        ""
      }
      finally {
        // An error of the answer can come while the process still runs.
        if (!process.waitFor(5, TimeUnit.SECONDS)) kill(process)
      }
      if (cancelled()) throw CancellationException()
      if (System.nanoTime() > end) throw AiException("${arguments.first()} did not answer in ${timeout.toSeconds()} seconds")
      errorReader.join(1_000)
      val code = process.waitFor()
      if (code != 0) throw AiException("${arguments.first()} stopped with the exit code $code: ${errors.toString().trim().takeLast(MAX_MESSAGE)}")
      return answer
    }
    finally {
      folder.toFile().deleteRecursively()
    }
  }

  /** The program and its arguments. */
  fun arguments(request: AiRequest): List<String> {
    val words = ParametersListUtil.parse(endpoint.command)
    if (endpoint.provider == AiProvider.COMMAND) {
      if (words.isEmpty()) throw AiException("The command is empty. Set it in Settings | Tools | ReStudio Data AI.")
      return listOf(find(words.first()) ?: throw missing(words.first())) + words.drop(1)
    }
    // A path can contain spaces, so the field of Claude Code is one path.
    val name = endpoint.command.trim().ifEmpty { "claude" }
    return buildList {
      add(find(name) ?: throw missing(name))
      addAll(listOf("-p", "--output-format", "stream-json", "--verbose", "--include-partial-messages"))
      addAll(listOf("--tools", "", "--strict-mcp-config", "--setting-sources", "", "--disable-slash-commands", "--no-session-persistence"))
      if (endpoint.model.isNotBlank()) addAll(listOf("--model", endpoint.model))
      addAll(listOf("--system-prompt", request.system))
    }
  }

  private fun missing(name: String) = AiException("Cannot find the command \"$name\". Install it, or set its full path in Settings | Tools | ReStudio Data AI.")

  /** The full path of the program [name]. An IDE that starts from the desktop can have a short `PATH`, so the usual folders are also searched. */
  private fun find(name: String): String? {
    val expanded = if (name.startsWith("~/")) System.getProperty("user.home") + name.drop(1) else name
    if (File(expanded).isAbsolute) return expanded.takeIf { File(it).canExecute() }
    val home = System.getProperty("user.home")
    val path = environment.entries.firstOrNull { it.key.equals("PATH", ignoreCase = true) }?.value.orEmpty()
    val folders = path.split(File.pathSeparatorChar).filter { it.isNotEmpty() } + listOf("$home/.local/bin", "/opt/homebrew/bin", "/usr/local/bin")
    val names = if (SystemInfo.isWindows) listOf("$expanded.exe", "$expanded.cmd", expanded) else listOf(expanded)
    return folders.asSequence().flatMap { folder -> names.asSequence().map { File(folder, it) } }.firstOrNull { it.isFile && it.canExecute() }?.path
  }

  private fun start(arguments: List<String>, folder: Path): Process {
    val builder = ProcessBuilder(arguments).directory(folder.toFile())
    builder.environment().apply {
      clear()
      putAll(environment)
      // Claude Code sets these for its child processes. They would make the new process a part of the old session.
      keys.removeIf { it == "CLAUDECODE" || it.startsWith("CLAUDE_CODE_SESSION") || it == "CLAUDE_CODE_ENTRYPOINT" }
    }
    return try {
      builder.start()
    }
    catch (e: IOException) {
      throw AiException("Cannot start ${arguments.first()}: ${e.message}")
    }
  }

  /** Reads the JSON lines of Claude Code. The text comes in parts, and the last line has the result. */
  private fun readClaude(output: InputStream, onText: (String) -> Unit): String {
    val answer = StringBuilder()
    var result: String? = null
    output.bufferedReader().forEachLine { line ->
      val event = runCatching { JsonParser.parseString(line) as? JsonObject }.getOrNull() ?: return@forEachLine
      when (event.text("type")) {
        "stream_event" -> {
          val delta = (event.get("event") as? JsonObject)?.get("delta") as? JsonObject
          val text = delta?.takeIf { it.text("type") == "text_delta" }?.text("text").orEmpty()
          if (text.isNotEmpty()) {
            answer.append(text)
            onText(text)
          }
        }
        "result" -> {
          val text = event.text("result")
          if (event.get("is_error")?.asBoolean == true) throw AiException("Claude Code: " + (text ?: event.text("subtype") ?: "unknown error"))
          result = text
        }
      }
    }
    if (answer.isNotEmpty()) return answer.toString()
    return result.orEmpty().also { if (it.isNotEmpty()) onText(it) }
  }

  private fun readText(output: InputStream, onText: (String) -> Unit): String {
    val answer = StringBuilder()
    val reader = output.bufferedReader()
    val buffer = CharArray(4096)
    while (true) {
      val size = reader.read(buffer)
      if (size < 0) return answer.toString()
      val text = String(buffer, 0, size)
      answer.append(text)
      onText(text)
    }
  }

  /** A tool can be a script that starts the real program, so the child processes stop too. */
  private fun kill(process: Process) {
    process.descendants().forEach { it.destroyForcibly() }
    process.destroyForcibly()
  }

  private fun JsonObject.text(name: String): String? = get(name)?.takeIf { it.isJsonPrimitive }?.asString

  private companion object {
    const val MAX_ERROR = 20_000
    const val MAX_MESSAGE = 500
  }
}
