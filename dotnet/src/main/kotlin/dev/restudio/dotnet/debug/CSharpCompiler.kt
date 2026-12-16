package dev.restudio.dotnet.debug

import com.google.gson.Gson
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.io.NioFiles
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.text.VersionComparatorUtil
import dev.restudio.dotnet.DotnetBundle
import dev.restudio.dotnet.sdk.DotnetSdk
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Compiles the expressions of the debugger with `evaluator/Evaluator.cs`.
 *
 * The program uses the Roslyn of the installed .NET SDK, so the plugin does not ship a compiler. The first use compiles the
 * program itself (about one second). It then stays alive, because the start of Roslyn takes longer than an expression.
 */
@Service(Service.Level.APP)
class CSharpCompiler : Disposable {
  data class Value(val type: String, val isNull: Boolean)

  /** One of these is there: [needs], or [call] with [library], or [error]. */
  class Answer(
    val needs: List<String>? = null,
    val call: String? = null,
    val error: String? = null,
    val library: String? = null,
    /** The debugger makes the assignments of [before] first. It makes those of [after] when [ready] is true after the call. */
    val before: List<Assignment>? = null,
    val ready: String? = null,
    val after: List<Assignment>? = null,
  )

  /** Gives [target] the value of the expression [value]. When the expression [has] is false, the value is `null`. */
  class Assignment(val target: String, val value: String, val has: String? = null)

  @Suppress("unused")
  private class Request(
    val source: String, val file: String, val line: Int, val expression: String,
    val modules: Collection<String>, val output: String, val name: String, val values: Map<String, Value>,
  )

  private class Sdk(val host: Path, val version: String, val roslyn: Path)

  private val gson = Gson()
  private var process: Process? = null

  fun isAvailable(): Boolean = sdk() != null

  /** Compiles [expression] for the place [line] (from 1) in [file]. It waits for the compiler, so call it on a background thread. */
  @Synchronized
  fun compile(expression: String, file: Path, line: Int, modules: Collection<String>, values: Map<String, Value>): Answer = try {
    val running = process?.takeIf { it.isAlive } ?: start().also { process = it }
    val name = "RsEval" + UUID.randomUUID().toString().replace("-", "")
    val request = gson.toJson(Request(file.readText(), file.toString(), line, expression, modules, output.toString(), name, values))
    val timeout = AppExecutorUtil.getAppScheduledExecutorService().schedule({ running.destroyForcibly() }, TIMEOUT_SECONDS, TimeUnit.SECONDS)
    try {
      running.outputStream.apply { write((request + "\n").toByteArray()); flush() }
      val answer = running.inputReader().readLine() ?: throw IOException("The compiler stopped")
      gson.fromJson(answer, Answer::class.java).let {
        Answer(it.needs, it.call, it.error, output.resolve("$name.dll").toString(), it.before, it.ready, it.after)
      }
    }
    finally {
      timeout.cancel(false)
    }
  }
  catch (e: IOException) {
    LOG.warn("Cannot compile an expression of the debugger", e)
    Answer(error = DotnetBundle.message("evaluate.compiler.failed", e.message.orEmpty()))
  }

  override fun dispose() {
    process?.destroy()
    runCatching { NioFiles.deleteRecursively(output) }
  }

  private val root: Path get() = PathManager.getSystemDir().resolve("restudio-csharp-evaluator")

  /** The libraries of this IDE run. A debugged program holds its library only while it runs. */
  private val output: Path by lazy { root.resolve("run-" + ProcessHandle.current().pid()).createDirectories() }

  private fun start(): Process {
    val sdk = sdk() ?: throw IOException("No .NET SDK")
    val source = checkNotNull(javaClass.getResource("/evaluator/Evaluator.cs")).readText()
    val directory = root.resolve("${sdk.version}-${source.hashCode().toUInt().toString(16)}")
    val program = directory.resolve("Evaluator.dll")
    if (!program.exists()) build(sdk, source, directory, program)
    return GeneralCommandLine(sdk.host.toString(), "exec", "--runtimeconfig", sdk.roslyn.resolve("csc.runtimeconfig.json").toString(), program.toString(), sdk.roslyn.toString())
      .withEnvironment(DotnetSdk.environment())
      .toProcessBuilder().redirectError(ProcessBuilder.Redirect.DISCARD).start()
  }

  private fun build(sdk: Sdk, source: String, directory: Path, program: Path) {
    val file = directory.createDirectories().resolve("Evaluator.cs").apply { writeText(source) }
    val runtime = newest(sdk.host.resolveSibling("shared/Microsoft.NETCore.App")) ?: throw IOException("No .NET runtime")
    val references = runtime.listDirectoryEntries("*.dll").filter { LIBRARY.matches(it.name) && "Native" !in it.name } +
                     listOf("Microsoft.CodeAnalysis.dll", "Microsoft.CodeAnalysis.CSharp.dll").map(sdk.roslyn::resolve)
    // A stop in the middle must not leave a broken program.
    val temporary = directory.resolve("build").createDirectories().resolve(program.name)
    val command = GeneralCommandLine(sdk.host.toString(), "exec", sdk.roslyn.resolve("csc.dll").toString(),
                                     "-nologo", "-noconfig", "-nostdlib", "-langversion:preview", "-out:$temporary")
      .withParameters(references.map { "-r:$it" }).withParameters(file.toString()).withEnvironment(DotnetSdk.environment())
    val result = CapturingProcessHandler(command).runProcess(TimeUnit.SECONDS.toMillis(BUILD_TIMEOUT_SECONDS).toInt())
    if (result.exitCode != 0) throw IOException((result.stdout + result.stderr).trim().lineSequence().first())
    Files.move(temporary, program)
  }

  private fun sdk(): Sdk? {
    val host = DotnetSdk.host() ?: return null
    val sdk = newest(host.resolveSibling("sdk")) { it.resolve("Roslyn/bincore/csc.dll").exists() } ?: return null
    return Sdk(host, sdk.name, sdk.resolve("Roslyn/bincore"))
  }

  private fun newest(parent: Path, accepts: (Path) -> Boolean = { true }): Path? {
    if (!parent.isDirectory()) return null
    return parent.listDirectoryEntries().filter { it.isDirectory() && accepts(it) }.maxWithOrNull { a, b -> VersionComparatorUtil.compare(a.name, b.name) }
  }

  companion object {
    private val LOG = logger<CSharpCompiler>()
    private val LIBRARY = Regex("""(System\..*|Microsoft\..*|System|netstandard|mscorlib)\.dll""")
    private const val TIMEOUT_SECONDS = 30L
    private const val BUILD_TIMEOUT_SECONDS = 60L

    fun getInstance(): CSharpCompiler = service()
  }
}
