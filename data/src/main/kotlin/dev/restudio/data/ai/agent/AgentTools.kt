package dev.restudio.data.ai.agent

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dev.restudio.data.ai.mcp.McpToolError
import dev.restudio.data.ai.mcp.McpTools
import java.io.File
import java.nio.charset.MalformedInputException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.relativeTo

/** An error of a tool call, with a message for the model. */
class AgentToolError(message: String) : Exception(message)

/** The output of a command of [AgentTools.runCommand]. */
data class CommandResult(val exitCode: Int?, val output: String)

/**
 * The IDE side of the tools: the approval of the user, the files and the commands. The tools call it on a background
 * thread.
 */
/** One problem that the IDE found in a file. [line] starts at 1. */
data class AgentProblem(val line: Int, val severity: String, val text: String)

interface AgentHost {
  /** Asks the user to accept a change of [path]. [before] is null for a new file. */
  fun approveEdit(path: Path, before: String?, after: String): Boolean

  /** Asks the user to accept the command. */
  fun approveCommand(command: String): Boolean

  /** The text of the file, with the changes that the editor did not save yet. */
  fun readText(path: Path): String = Files.readString(path)

  /** Writes the file. The IDE writes it through the editor, so the user can undo the change. */
  fun writeText(path: Path, text: String) {
    Files.createDirectories(path.parent)
    Files.writeString(path, text)
  }

  /** True when the user stopped the task. A running command then stops. */
  fun isCancelled(): Boolean = false

  /** Gets the new output of a running command while it runs. */
  fun onCommandOutput(text: String) = Unit

  /** Runs [command] in [directory]. The IDE saves the open files first and reloads the changed files after it. */
  fun run(command: String, directory: Path, timeoutSeconds: Long): CommandResult = runShell(command, directory, timeoutSeconds, ::isCancelled, ::onCommandOutput)

  /** Runs [command] on the SSH [host] in [folder]. */
  fun runRemote(host: String, folder: String, command: String, timeoutSeconds: Long): CommandResult =
    runSsh(host, folder, command, Path.of(System.getProperty("user.home")), timeoutSeconds, ::isCancelled, ::onCommandOutput)

  /** Asks the user to accept the command on the SSH [host]. */
  fun approveRemoteCommand(host: String, command: String): Boolean = approveCommand(command)

  /** Asks the user to let the agent use the internet. [what] tells the search or the address. */
  fun approveWeb(what: String): Boolean = true

  /** Asks the user to run the tool of an MCP server that can change things. [arguments] is the JSON of the call. */
  fun approveMcp(server: String, tool: String, arguments: String): Boolean = approveCommand("MCP $server: $tool $arguments")

  /**
   * The problems that the IDE finds in [path]: the errors, and also the warnings when [warnings] is true. Null when
   * the host cannot check files.
   */
  fun problems(path: Path, warnings: Boolean): List<AgentProblem>? = null

  /**
   * The uncommitted changes under [folder] as a unified diff, from the version control of the IDE. Empty when there
   * are no changes. Null when the host has no version control.
   */
  fun changes(folder: Path): String? = null

  /** The declarations with the name [query] from the index of the IDE. Null when the host has no index. */
  fun findSymbols(query: String): List<AgentSymbol>? = null

  /** The declarations with the name [query] and the places that use them. Null when the host has no index. */
  fun findUsages(query: String): AgentUsages? = null

  /**
   * Renames the declaration [name] to [newName] with the rename refactoring of the IDE, so each usage changes too.
   * [file] picks one declaration when more have the name. It gives the text for the model, or null when the host has
   * no refactoring.
   */
  fun rename(name: String, file: Path?, newName: String): String? = null

  /** The run configurations of the IDE. Null when the host has none. */
  fun runConfigurations(): List<AgentRunConfiguration>? = null

  /** Asks the user to run the run configuration [name]. */
  fun approveRunConfiguration(name: String): Boolean = approveCommand("Run configuration: $name")

  /** Runs the run configuration [name] and waits until it stops. Null when the host has no run configurations. */
  fun runConfiguration(name: String, timeoutSeconds: Long): AgentRunResult? = null

  companion object {
    private val windows = System.getProperty("os.name").startsWith("Windows")

    /** Runs [command] with the shell of the system and gives the joined output. */
    fun runShell(command: String, directory: Path, timeoutSeconds: Long, cancelled: () -> Boolean = { false }, output: (String) -> Unit = {}): CommandResult {
      val shell = if (windows) listOf("cmd.exe", "/c", command) else listOf(System.getenv("SHELL")?.takeIf { File(it).canExecute() } ?: "/bin/sh", "-c", command)
      return runProcess(shell, directory, timeoutSeconds, cancelled, output)
    }

    /**
     * The `ssh` command line that runs [command] on [host] in [folder]. `ssh` reads the user configuration, so a host
     * alias, a key, the agent and a jump host work. BatchMode stops a password prompt, which nobody can answer.
     */
    fun sshCommand(host: String, folder: String, command: String): List<String> {
      val remote = if (folder.isBlank()) command else "cd ${shellQuote(folder)} && $command"
      return listOf("ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=15", host, remote)
    }

    /** Runs [command] on the SSH [host]. */
    fun runSsh(
      host: String, folder: String, command: String, directory: Path, timeoutSeconds: Long,
      cancelled: () -> Boolean = { false }, output: (String) -> Unit = {},
    ): CommandResult = runProcess(sshCommand(host, folder, command), directory, timeoutSeconds, cancelled, output)

    /** Gives the bytes of [file] after [from] to [onOutput] and gives the new size. */
    private fun sendNew(file: Path, from: Long, onOutput: (String) -> Unit): Long {
      val size = runCatching { Files.size(file) }.getOrDefault(from)
      if (size <= from) return from
      val count = (size - from).coerceAtMost(64_000L).toInt()
      val bytes = java.io.RandomAccessFile(file.toFile(), "r").use { input ->
        input.seek(from)
        ByteArray(count).also { input.readFully(it) }
      }
      runCatching { onOutput(String(bytes, Charsets.UTF_8)) }
      return from + count
    }

    fun shellQuote(text: String): String = "'" + text.replace("'", "'\\''") + "'"

    /** Runs the process until it ends, the timeout ends or [cancelled] gives true. Then it stops the process and its children. */
    private fun runProcess(commandLine: List<String>, directory: Path, timeoutSeconds: Long, cancelled: () -> Boolean, onOutput: (String) -> Unit): CommandResult {
      val output = Files.createTempFile("restudio-agent", ".out")
      try {
        val process = ProcessBuilder(commandLine).directory(directory.toFile()).redirectErrorStream(true)
          .redirectOutput(output.toFile()).redirectInput(ProcessBuilder.Redirect.from(File(if (windows) "NUL" else "/dev/null"))).start()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        var finished = false
        var stopped = false
        var read = 0L
        while (!finished) {
          finished = process.waitFor(200, TimeUnit.MILLISECONDS)
          if (finished) break
          read = sendNew(output, read, onOutput)
          stopped = cancelled()
          if (stopped || System.nanoTime() > deadline) break
        }
        if (!finished) {
          process.descendants().forEach { it.destroyForcibly() }
          process.destroyForcibly()
        }
        val text = String(Files.readAllBytes(output), Charsets.UTF_8)
        if (stopped) return CommandResult(null, text + "\n[The user stopped the command.]")
        return CommandResult(if (finished) process.exitValue() else null, text)
      }
      finally {
        Files.deleteIfExists(output)
      }
    }
  }
}

/**
 * The tools of the coding agent: read, search and change the files of the project, and run commands. A file tool
 * works only inside [root]. A change and a command need the approval of the user, except the commands that
 * [allowedCommands] allows. [dataTools] adds the database and log tools of the MCP server.
 */
class AgentTools(
  private val root: Path,
  private val host: AgentHost,
  private val allowedCommands: () -> List<String> = { emptyList() },
  private val dataTools: McpTools? = null,
  /** The SSH host of the tool run_remote. Empty means no run_remote tool. */
  private val sshHost: () -> String = { "" },
  /** The folder of the commands on the SSH host. Empty means the home folder. */
  private val sshFolder: () -> String = { "" },
  /** The files and folders that the user attached. read_file and search can read them also outside the project. */
  private val attached: () -> Set<Path> = { emptySet() },
  /** The web tools. Null or off means no web_search and no web_fetch. */
  private val web: AgentWeb? = null,
  /** True in the plan mode: the tools that change files or run commands are not given. */
  private val readOnly: () -> Boolean = { false },
  /** The MCP servers of the user. Their tools have names that start with mcp_. */
  private val mcp: AgentMcp? = null,
) {
  private val rootPath: Path = root.toAbsolutePath().normalize()

  fun definitions(): List<AgentTool> = allDefinitions().filter { !readOnly() || it.name !in CHANGING_TOOLS } +
                                       mcpTools().filter { !readOnly() || it.readOnly }.map { AgentTool(it.name, it.description, it.schema) }

  /** The tools of the MCP servers. The first call starts the servers. */
  private fun mcpTools(): List<AgentMcpTool> = mcp?.tools() ?: emptyList()

  private fun allDefinitions(): List<AgentTool> = buildList {
    add(AgentTool(
      "list_files",
      "Lists the files of a folder of the project. With a glob pattern such as \"**/*.kt\", it lists the matching files of all subfolders.",
      schema(
        "path" to prop("string", "The folder, relative to the project root, or the full path of an attached folder. Empty means the root."),
        "pattern" to prop("string", "A glob pattern for the file paths, for example \"src/**/*.ts\"."),
      ),
    ))
    add(AgentTool(
      "read_file",
      "Reads a text file of the project. The lines have numbers. Read a file before you change it.",
      schema(
        "path" to prop("string", "The file, relative to the project root, or the full path of an attached file."),
        "start_line" to prop("integer", "The first line, from 1."),
        "line_count" to prop("integer", "The number of lines. The default is $READ_LINES."),
        required = listOf("path"),
      ),
    ))
    add(AgentTool(
      "search",
      "Finds a text in the files of the project. It gives the file, the line number and the line of each match.",
      schema(
        "text" to prop("string", "The text to find. It is case sensitive."),
        "path" to prop("string", "A folder or a file, relative to the project root, to search only there."),
        "regex" to prop("boolean", "True when the text is a Java regular expression."),
        required = listOf("text"),
      ),
    ))
    add(AgentTool(
      "find_symbol",
      "Finds where a class, a function, a method or another declaration is, with the index of the IDE. " +
      "It is faster and more exact than search for a name. It gives the file and the line of each declaration.",
      schema("name" to prop("string", "The name of the declaration, for example UserService or findById."), required = listOf("name")),
    ))
    add(AgentTool(
      "find_usages",
      "Finds the places that use a class, a function, a method or a field, with the references of the IDE. " +
      "Use it before you change or rename a declaration. It gives the file, the line number and the line of each place.",
      schema("name" to prop("string", "The name of the declaration, for example findById."), required = listOf("name")),
    ))
    add(AgentTool(
      "rename_symbol",
      "Renames a class, a function, a method, a field or a variable with the rename refactoring of the IDE. " +
      "The IDE changes the declaration and each usage in the project, also in other files. Use it, not edit_file, for a rename.",
      schema(
        "name" to prop("string", "The current name of the declaration."),
        "new_name" to prop("string", "The new name."),
        "path" to prop("string", "Optional. The file of the declaration, relative to the project root, when more declarations have the name."),
        required = listOf("name", "new_name"),
      ),
    ))
    add(AgentTool(
      "get_problems",
      "Gives the errors and the warnings that the IDE finds in a file, with the line numbers. " +
      "The IDE uses the code analysis of the language, so it finds errors without a build.",
      schema("path" to prop("string", "The file, relative to the project root."), required = listOf("path")),
    ))
    add(AgentTool(
      "get_changes",
      "Gives the uncommitted changes of the project as a unified diff, from the version control of the IDE. " +
      "Use it to review the work, to find what the user changed, or to write a commit message.",
      schema("path" to prop("string", "Optional. A folder or a file, relative to the project root. The default is the whole project.")),
    ))
    add(AgentTool(
      "list_run_configurations",
      "Lists the run configurations of the IDE: the tests, the builds and the applications that the project defines. " +
      "Use run_configuration to run one.",
      schema(),
    ))
    add(AgentTool(
      "run_configuration",
      "Runs a run configuration of the IDE, as the Run button does, and waits until it stops. It gives the exit code, " +
      "the test results with the failed tests, and the output. Use it to run the tests of the project. The user must accept it. " +
      "Do not run a configuration that does not stop, such as a server.",
      schema(
        "name" to prop("string", "The name of the run configuration, from list_run_configurations."),
        "timeout_seconds" to prop("integer", "Stops the run after this time. The default is $COMMAND_TIMEOUT, the maximum is $MAX_COMMAND_TIMEOUT."),
        required = listOf("name"),
      ),
    ))
    add(AgentTool(
      "edit_file",
      "Replaces one exact text of a file with a new text. old_text must occur exactly once: include enough lines to make it unique. " +
      "The user sees the change and can reject it.",
      schema(
        "path" to prop("string", "The file, relative to the project root."),
        "old_text" to prop("string", "The exact text to replace, with the same spaces and indents."),
        "new_text" to prop("string", "The new text."),
        required = listOf("path", "old_text", "new_text"),
      ),
    ))
    add(AgentTool(
      "write_file",
      "Writes the full text of a file. Use it for a new file. For a change in a file, use edit_file. The user can reject it.",
      schema(
        "path" to prop("string", "The file, relative to the project root."),
        "content" to prop("string", "The full text of the file."),
        required = listOf("path", "content"),
      ),
    ))
    add(AgentTool(
      "run_command",
      "Runs a shell command on this computer in the project root and gives its output, for example a build, a test or git. " + COMMAND_RULES,
      schema(
        "command" to prop("string", "The command."),
        "timeout_seconds" to prop("integer", "Stops the command after this time. The default is $COMMAND_TIMEOUT, the maximum is $MAX_COMMAND_TIMEOUT."),
        required = listOf("command"),
      ),
    ))
    val remote = sshHost()
    if (remote.isNotEmpty()) add(AgentTool(
      "run_remote",
      "Runs a shell command on the server $remote over SSH and gives its output" +
      sshFolder().let { if (it.isEmpty()) "." else ", in the folder $it." } +
      " The files of the other tools are on this computer. To copy a file to the server, use run_command with scp. " + COMMAND_RULES,
      schema(
        "command" to prop("string", "The command."),
        "timeout_seconds" to prop("integer", "Stops the command after this time. The default is $COMMAND_TIMEOUT, the maximum is $MAX_COMMAND_TIMEOUT."),
        required = listOf("command"),
      ),
    ))
    if (web?.enabled == true) {
      add(AgentTool(
        "web_search",
        "Searches the internet and gives the titles, the addresses and short texts of the results. " +
        "Use it for documentation, error messages and current information. Then use web_fetch to read a page.",
        schema("query" to prop("string", "The search words."), required = listOf("query")),
      ))
      add(AgentTool(
        "code_search",
        "Searches the code of the public repositories on GitHub and of the repositories that the user can read. " +
        "Use it to find examples of an API. The query uses the GitHub code search syntax.",
        schema(
          "query" to prop("string", "The words or the exact code to find."),
          "language" to prop("string", "Optional. A language, for example kotlin."),
          "repository" to prop("string", "Optional. One repository, as owner/name."),
          required = listOf("query"),
        ),
      ))
      add(AgentTool(
        "web_fetch",
        "Gives the text of a web page. A long page is cut; read only the pages that you need.",
        schema("url" to prop("string", "The full http or https address."), required = listOf("url")),
      ))
    }
    dataTools?.definitions()?.forEach { element ->
      val tool = element.asJsonObject
      add(AgentTool(tool.get("name").asString, tool.get("description").asString, tool.getAsJsonObject("inputSchema")))
    }
  }

  /** Runs the call and gives the text for the model. A wrong call gives an error text, so the model can try again. */
  fun call(call: AgentToolCall): AgentToolResult {
    val arguments = AgentChat.parseArguments(call.arguments)
      ?: return AgentToolResult("Error: the arguments are not a JSON object: ${call.arguments.take(200)}", true)
    return try {
      AgentToolResult(run(call.name, arguments), false)
    }
    catch (e: AgentToolError) {
      AgentToolResult("Error: ${e.message}", true)
    }
    catch (e: McpToolError) {
      AgentToolResult("Error: ${e.message}", true)
    }
    catch (e: AgentMcpError) {
      AgentToolResult("Error: ${e.message}", true)
    }
    catch (e: java.io.IOException) {
      AgentToolResult("Error: ${e.message ?: e.javaClass.simpleName}", true)
    }
  }

  private fun run(name: String, arguments: JsonObject): String {
    if (readOnly() && name in CHANGING_TOOLS) throw AgentToolError("The plan mode cannot change files or run commands. Give the plan to the user.")
    return runTool(name, arguments)
  }

  private fun runTool(name: String, arguments: JsonObject): String = when (name) {
    "list_files" -> listFiles(arguments.text("path"), arguments.text("pattern"))
    "read_file" -> readFile(arguments.required("path"), arguments.int("start_line") ?: 1, arguments.int("line_count") ?: READ_LINES)
    "search" -> search(arguments.required("text", trim = false), arguments.text("path"), arguments.bool("regex"))
    "get_problems" -> problems(arguments.required("path"))
    "get_changes" -> changes(arguments.text("path"))
    "list_run_configurations" -> runConfigurations()
    "run_configuration" -> runConfiguration(arguments.required("name"), timeout(arguments))
    "find_symbol" -> findSymbol(arguments.required("name"))
    "find_usages" -> findUsages(arguments.required("name"))
    "rename_symbol" -> {
      val newName = arguments.required("new_name")
      if (!Regex("[\\p{L}_$][\\p{L}\\p{N}_$]*").matches(newName)) throw AgentToolError("new_name must be one identifier: $newName")
      host.rename(arguments.required("name"), arguments.text("path")?.let(::resolve), newName)
        ?: throw AgentToolError("The IDE refactoring is not available here. Use edit_file.")
    }
    "edit_file" -> editFile(arguments.required("path"), arguments.required("old_text", trim = false), arguments.raw("new_text") ?: throw AgentToolError("new_text is missing"))
    "write_file" -> writeFile(arguments.required("path"), arguments.raw("content") ?: throw AgentToolError("content is missing"))
    "run_command" -> runCommand(arguments.required("command"), timeout(arguments), remote = false)
    "run_remote" -> {
      if (sshHost().isEmpty()) throw AgentToolError("No SSH server is set. Use run_command.")
      runCommand(arguments.required("command"), timeout(arguments), remote = true)
    }
    "web_search" -> {
      val tools = web?.takeIf { it.enabled } ?: throw AgentToolError("The web tools are off.")
      val query = arguments.required("query")
      if (!host.approveWeb("search: $query")) REJECTED else AgentWeb.format(query, tools.search(query))
    }
    "code_search" -> {
      val tools = web?.takeIf { it.enabled } ?: throw AgentToolError("The web tools are off.")
      val query = arguments.required("query")
      if (!host.approveWeb("GitHub code search: $query")) REJECTED
      else shorten(tools.searchGithubCode(query, arguments.text("language"), arguments.text("repository")))
    }
    "web_fetch" -> {
      val tools = web?.takeIf { it.enabled } ?: throw AgentToolError("The web tools are off.")
      val url = tools.checkUrl(arguments.required("url")).toString()
      if (!host.approveWeb(url)) REJECTED else shorten(tools.fetch(url))
    }
    else -> {
      mcpTools().firstOrNull { it.name == name }?.let { tool ->
        if (!tool.readOnly && readOnly()) throw AgentToolError("The plan mode cannot run the tools that change things.")
        if (!tool.readOnly && !host.approveMcp(tool.server, tool.tool, arguments.toString())) return REJECTED
        return shorten(mcp!!.call(name, arguments))
      }
      val tools = dataTools ?: throw AgentToolError("Unknown tool: $name")
      GSON.toJson(tools.call(name, arguments))
    }
  }

  /** The path inside the project. A path outside the project is an error. */
  fun resolve(path: String?): Path {
    val clean = path.orEmpty().trim().removePrefix("./")
    val resolved = (if (clean.isEmpty()) rootPath else rootPath.resolve(clean)).toAbsolutePath().normalize()
    if (!resolved.startsWith(rootPath)) throw AgentToolError("The path $path is outside the project. Use a path relative to the project root.")
    return resolved
  }

  /** The path for a read: an attached file or folder by its full path, or else a path in the project. */
  fun resolveRead(path: String?): Path {
    val text = path.orEmpty().trim()
    if (text.isNotEmpty()) {
      val full = runCatching { Path.of(text.replaceFirst("~", System.getProperty("user.home"))) }.getOrNull()
      if (full != null && full.isAbsolute) {
        val normalized = full.toAbsolutePath().normalize()
        if (attached().any { normalized.startsWith(it.toAbsolutePath().normalize()) }) return normalized
      }
    }
    return resolve(path)
  }

  private fun relative(path: Path): String =
    if (path.startsWith(rootPath)) path.relativeTo(rootPath).toString().replace(File.separatorChar, '/').ifEmpty { "." } else path.toString()

  private fun listFiles(path: String?, pattern: String?): String {
    val folder = resolveRead(path)
    if (!folder.isDirectory()) throw AgentToolError("${path ?: "."} is not a folder")
    val lines = mutableListOf<String>()
    var more = false
    if (pattern == null) {
      Files.list(folder).use { stream ->
        stream.sorted().forEach { child ->
          if (lines.size >= MAX_LIST) {
            more = true
            return@forEach
          }
          if (!(child.isDirectory() && child.name in SKIPPED)) lines.add(relative(child) + if (child.isDirectory()) "/" else "")
        }
      }
    }
    else {
      val matcher = FileSystems.getDefault().getPathMatcher("glob:$pattern")
      walk(folder) { file ->
        if (matcher.matches(file.relativeTo(folder)) || matcher.matches(file.relativeTo(rootPath))) {
          if (lines.size >= MAX_LIST) {
            more = true
            return@walk false
          }
          lines.add(relative(file))
        }
        true
      }
    }
    if (lines.isEmpty()) return "No files."
    return lines.joinToString("\n") + if (more) "\n[More files. Use a pattern or a subfolder.]" else ""
  }

  private fun readFile(path: String, startLine: Int, lineCount: Int): String {
    val file = resolveRead(path)
    if (!file.isRegularFile()) throw AgentToolError("$path is not a file. Use list_files to find the file.")
    val lines = text(file).lines()
    val first = startLine.coerceIn(1, lines.size.coerceAtLeast(1))
    val count = lineCount.coerceIn(1, MAX_READ_LINES)
    val last = (first + count - 1).coerceAtMost(lines.size)
    val body = (first..last).joinToString("\n") { number -> "$number\t" + lines[number - 1].let { if (it.length > MAX_LINE) it.take(MAX_LINE) + "…" else it } }
    val tail = if (last < lines.size) "\n[Lines $first-$last of ${lines.size}. Read more with start_line=${last + 1}.]" else ""
    return body + tail
  }

  private fun search(text: String, path: String?, regex: Boolean): String {
    if (text.isEmpty()) throw AgentToolError("text is empty")
    val pattern = if (regex) runCatching { Regex(text) }.getOrElse { throw AgentToolError("The regular expression is not valid: ${it.message}") } else null
    val start = resolveRead(path)
    val hits = mutableListOf<String>()
    var more = false
    val visit = visit@{ file: Path ->
      if (Files.size(file) > MAX_SEARCH_SIZE) return@visit true
      val content = runCatching { Files.readString(file) }.getOrNull() ?: return@visit true
      if (pattern == null && !content.contains(text) || pattern != null && !pattern.containsMatchIn(content)) return@visit true
      content.lineSequence().forEachIndexed { index, line ->
        if (pattern?.containsMatchIn(line) ?: line.contains(text)) {
          if (hits.size >= MAX_HITS) {
            more = true
            return@visit false
          }
          hits.add("${relative(file)}:${index + 1}: ${line.trim().take(MAX_LINE)}")
        }
      }
      true
    }
    if (start.isRegularFile()) visit(start) else walk(start, visit)
    if (hits.isEmpty()) return "No matches."
    return hits.joinToString("\n") + if (more) "\n[More matches. Use a longer text or a path.]" else ""
  }

  private fun editFile(path: String, oldText: String, newText: String): String {
    val file = resolve(path)
    if (!file.isRegularFile()) throw AgentToolError("$path is not a file. Use write_file for a new file.")
    val before = text(file)
    val (from, to) = locate(before, oldText) ?: throw AgentToolError("old_text is not in $path. Read the file again and copy the exact text.")
    val after = before.substring(0, from) + newText + before.substring(to)
    if (after == before) return "No change: new_text is the same as old_text."
    if (!host.approveEdit(file, before, after)) return REJECTED
    host.writeText(file, after)
    return "Changed $path." + errorsAfterChange(file, path)
  }

  private fun findSymbol(name: String): String {
    val symbols = host.findSymbols(name) ?: throw AgentToolError("The IDE index is not available here. Use search.")
    if (symbols.isEmpty()) return "No declaration with the name $name. Try search."
    return AgentSymbols.format(symbols, rootPath)
  }

  private fun findUsages(name: String): String {
    val usages = host.findUsages(name) ?: throw AgentToolError("The IDE index is not available here. Use search.")
    if (usages.declarations.isEmpty()) return "No declaration with the name $name. Try search."
    return AgentSymbols.format(usages, rootPath)
  }

  private fun changes(path: String?): String {
    val folder = resolveRead(path)
    val diff = host.changes(folder) ?: throw AgentToolError("The IDE has no version control here. Use run_command with git diff.")
    return diff.ifBlank { "No uncommitted changes in ${path ?: "the project"}." }
  }

  private fun configurations(): List<AgentRunConfiguration> =
    host.runConfigurations() ?: throw AgentToolError("The IDE has no run configurations here. Use run_command.")

  private fun runConfigurations(): String {
    val configurations = configurations()
    if (configurations.isEmpty()) return "The project has no run configurations. Use run_command."
    return configurations.joinToString("\n") { "${it.name} (${it.type})" }
  }

  private fun runConfiguration(name: String, timeout: Int): String {
    val configurations = configurations()
    val configuration = configurations.firstOrNull { it.name == name } ?: configurations.firstOrNull { it.name.equals(name, ignoreCase = true) }
                        ?: throw AgentToolError("No run configuration $name. Use list_run_configurations.")
    if (!host.approveRunConfiguration(configuration.name)) return REJECTED
    val result = host.runConfiguration(configuration.name, timeout.toLong()) ?: throw AgentToolError("The IDE has no run configurations here. Use run_command.")
    return AgentRunFormat.format(configuration.name, result, timeout)
  }

  private fun problems(path: String): String {
    val file = resolveRead(path)
    if (!file.isRegularFile()) throw AgentToolError("$path is not a file")
    val problems = host.problems(file, warnings = true) ?: throw AgentToolError("The IDE cannot check the files here.")
    if (problems.isEmpty()) return "No problems in $path."
    return formatProblems(problems)
  }

  /** The errors in [file] after a change, so the model can fix them in the next step. Empty when the file has none. */
  private fun errorsAfterChange(file: Path, path: String): String {
    val errors = runCatching { host.problems(file, warnings = false) }.getOrNull()
    if (errors.isNullOrEmpty()) return ""
    return "\nThe IDE finds these errors in $path now:\n" + formatProblems(errors)
  }

  /**
   * The range of [oldText] in [text]. Models often change the line ends or the spaces at the end of the lines, so
   * a second try ignores them.
   */
  private fun locate(text: String, oldText: String): Pair<Int, Int>? {
    if (oldText.isEmpty()) return null
    val exact = text.indexOf(oldText)
    if (exact >= 0) {
      if (text.indexOf(oldText, exact + 1) >= 0) throw AgentToolError("old_text occurs more than once. Add more lines around it to make it unique.")
      return exact to exact + oldText.length
    }
    val wanted = oldText.replace("\r\n", "\n").lines().map { it.trimEnd() }
    val lines = text.lines()
    val starts = IntArray(lines.size + 1)
    for (i in lines.indices) starts[i + 1] = starts[i] + lines[i].length + 1
    var found: Pair<Int, Int>? = null
    for (i in 0..lines.size - wanted.size) {
      if ((wanted.indices).all { lines[i + it].trimEnd() == wanted[it] }) {
        if (found != null) throw AgentToolError("old_text occurs more than once. Add more lines around it to make it unique.")
        found = starts[i] to (starts[i + wanted.size] - 1).coerceAtMost(text.length)
      }
    }
    return found
  }

  private fun writeFile(path: String, content: String): String {
    val file = resolve(path)
    if (file.isDirectory()) throw AgentToolError("$path is a folder")
    val before = if (file.isRegularFile()) text(file) else null
    if (before == content) return "No change: the file has this text."
    if (!host.approveEdit(file, before, content)) return REJECTED
    host.writeText(file, content)
    return (if (before == null) "Created $path." else "Wrote $path.") + errorsAfterChange(file, path)
  }

  private fun timeout(arguments: JsonObject) = (arguments.int("timeout_seconds") ?: COMMAND_TIMEOUT).coerceIn(1, MAX_COMMAND_TIMEOUT)

  private fun runCommand(command: String, timeout: Int, remote: Boolean): String {
    val server = sshHost()
    val allowed = isAllowed(command, allowedCommands())
    if (!allowed && !(if (remote) host.approveRemoteCommand(server, command) else host.approveCommand(command))) return REJECTED
    val result = if (remote) host.runRemote(server, sshFolder(), command, timeout.toLong()) else host.run(command, rootPath, timeout.toLong())
    val output = shorten(result.output)
    val status = result.exitCode?.let { "Exit code $it." } ?: "The command did not stop in $timeout seconds and was stopped."
    return if (output.isBlank()) "$status No output." else "$status\n$output"
  }

  private fun text(file: Path): String {
    if (Files.size(file) > MAX_FILE_SIZE) throw AgentToolError("The file is larger than ${MAX_FILE_SIZE / 1_000_000} MB. Use search to find the lines.")
    return try {
      host.readText(file)
    }
    catch (_: MalformedInputException) {
      throw AgentToolError("The file is not a UTF-8 text file")
    }
  }

  /** Visits the files under [folder] without the build and VCS folders. [visit] stops the walk when it gives false. */
  private fun walk(folder: Path, visit: (Path) -> Boolean) {
    val stack = ArrayDeque(listOf(folder))
    while (stack.isNotEmpty()) {
      val current = stack.removeLast()
      val children = runCatching { Files.list(current).use { it.sorted().toList() } }.getOrDefault(emptyList())
      for (child in children) {
        if (child.isRegularFile() && !visit(child)) return
      }
      // The stack takes the folders in reverse order, so the walk visits them in name order.
      children.filter { it.isDirectory() && it.name !in SKIPPED && !Files.isSymbolicLink(it) }.reversed().forEach(stack::add)
    }
  }

  private fun JsonObject.raw(name: String): String? = get(name)?.takeIf { it.isJsonPrimitive }?.asString

  private fun JsonObject.text(name: String): String? = raw(name)?.trim()?.takeIf { it.isNotEmpty() }

  private fun JsonObject.required(name: String, trim: Boolean = true): String =
    (if (trim) text(name) else raw(name)?.takeIf { it.isNotEmpty() }) ?: throw AgentToolError("$name is missing")

  private fun JsonObject.int(name: String): Int? = get(name)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asDouble.toInt() }.getOrNull() }

  private fun JsonObject.bool(name: String): Boolean = get(name)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asBoolean }.getOrNull() } ?: false

  companion object {
    /** The tools that the plan mode does not give. */
    val CHANGING_TOOLS = setOf("edit_file", "write_file", "rename_symbol", "run_command", "run_remote", "run_configuration")

    /** The most problems that a tool result shows. */
    const val MAX_PROBLEMS = 30

    /** The problems as lines, for example "line 3: ERROR: ';' expected". */
    fun formatProblems(problems: List<AgentProblem>): String {
      val shown = problems.sortedBy { it.line }.take(MAX_PROBLEMS).joinToString("\n") { "line ${it.line}: ${it.severity}: ${it.text}" }
      return if (problems.size > MAX_PROBLEMS) shown + "\n[${problems.size - MAX_PROBLEMS} more problems.]" else shown
    }

    const val REJECTED = "The user rejected this. Do not try the same again. Ask the user what to do, or try another way."
    const val READ_LINES = 300
    private const val MAX_READ_LINES = 2000
    private const val MAX_LINE = 400
    private const val MAX_LIST = 300
    private const val MAX_HITS = 100
    private const val MAX_OUTPUT = 12_000
    private const val MAX_FILE_SIZE = 2_000_000L
    private const val MAX_SEARCH_SIZE = 1_000_000L
    const val COMMAND_TIMEOUT = 120
    const val MAX_COMMAND_TIMEOUT = 600
    private val SKIPPED = setOf(".git", ".idea", "node_modules", "build", "out", "target", "dist", "bin", "obj", ".gradle", "vendor", "__pycache__", ".venv")
    private val GSON = GsonBuilder().disableHtmlEscaping().create()

    private const val OUTPUT_HEAD = 3_000
    private const val COMMAND_RULES = "The user must accept the command. Do not run a command that does not stop, such as a server. " +
      "The output can be long: limit it in the command, for example with grep, head, tail or a count option."

    /** Keeps the start and the end of a long output. The end often has the result or the error. */
    fun shorten(output: String): String {
      if (output.length <= MAX_OUTPUT) return output
      val removed = output.length - MAX_OUTPUT
      return output.take(OUTPUT_HEAD) + "\n[$removed characters are not shown. Limit the output in the command to see them.]\n" +
        output.takeLast(MAX_OUTPUT - OUTPUT_HEAD)
    }

    /** Shell characters that join or change commands. A command with one of them always needs the approval. */
    private val CHAINS = listOf(";", "&", "|", "`", "$(", ">", "<", "\n")

    /** True when [command] starts with an allowed command and does not join other commands. */
    fun isAllowed(command: String, allowed: List<String>): Boolean {
      val trimmed = command.trim()
      if (CHAINS.any { it in trimmed }) return false
      return allowed.map { it.trim() }.filter { it.isNotEmpty() }.any { trimmed == it || trimmed.startsWith("$it ") }
    }

    private fun prop(type: String, description: String) = JsonObject().apply {
      addProperty("type", type)
      addProperty("description", description)
    }

    private fun schema(vararg properties: Pair<String, JsonObject>, required: List<String> = emptyList()) = JsonObject().apply {
      addProperty("type", "object")
      add("properties", JsonObject().apply { properties.forEach { (name, value) -> add(name, value) } })
      add("required", JsonArray().apply { required.forEach(::add) })
    }
  }
}

/** The result of a tool call. [isError] is true when the call failed. */
data class AgentToolResult(val text: String, val isError: Boolean)
