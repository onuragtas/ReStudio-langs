package dev.restudio.data.net

import com.intellij.util.EnvironmentUtil
import dev.restudio.data.DataBundle
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Runs the command line tools of the user, for example `kubectl`, with the environment of the terminal. */
object CommandTool {
  private const val SECONDS = 60L
  private val USUAL_FOLDERS = listOf("/opt/homebrew/bin", "/usr/local/bin", "/usr/bin", "/snap/bin")

  /** The output of a tool. [args] has no shell in between, so a value with a space or a quote is safe. */
  fun output(args: List<String>): String = read(args.first(), start(args, merge = false))

  /** The output of a command line in the shell of the user. */
  fun shell(command: String): String {
    val args = if (File.separatorChar == '\\') listOf("cmd", "/c", command) else listOf(System.getenv("SHELL")?.takeIf { File(it).canExecute() } ?: "/bin/sh", "-c", command)
    return read(command, builder(args).start())
  }

  fun start(args: List<String>, merge: Boolean = true): Process {
    val tool = find(args.first()) ?: throw IllegalStateException(DataBundle.message("net.error.no.tool", args.first()))
    return builder(listOf(tool) + args.drop(1)).redirectErrorStream(merge).start().also { it.outputStream.close() }
  }

  private fun builder(args: List<String>) = ProcessBuilder(args).apply {
    environment().putAll(EnvironmentUtil.getEnvironmentMap())
    directory(File(System.getProperty("user.home")))
  }

  private fun find(name: String): String? {
    if (File(name).isAbsolute) return name.takeIf { File(it).canExecute() }
    val folders = EnvironmentUtil.getValue("PATH").orEmpty().split(File.pathSeparatorChar).filter { it.isNotEmpty() } + USUAL_FOLDERS
    // On Windows, the tool is an EXE file or a script.
    val names = if (File.separatorChar == '\\') listOf("$name.exe", "$name.cmd", "$name.bat") else listOf(name)
    return folders.flatMap { folder -> names.map { File(folder, it) } }.firstOrNull { it.isFile && it.canExecute() }?.path
  }

  /** The error has the error text of the tool. The output can have a secret, so it is in no message. */
  private fun read(name: String, process: Process): String {
    val error = CompletableFuture.supplyAsync { process.errorStream.bufferedReader().readText() }
    val output = CompletableFuture.supplyAsync { process.inputStream.bufferedReader().readText() }
    if (!process.waitFor(SECONDS, TimeUnit.SECONDS)) {
      process.descendants().forEach { it.destroyForcibly() }
      process.destroyForcibly()
      throw IllegalStateException(DataBundle.message("net.error.tool", name, DataBundle.message("net.error.timeout", SECONDS)))
    }
    if (process.exitValue() != 0) throw IllegalStateException(DataBundle.message("net.error.tool", name, error.get().trim().ifEmpty { process.exitValue().toString() }))
    return output.get().trimEnd('\r', '\n')
  }
}
