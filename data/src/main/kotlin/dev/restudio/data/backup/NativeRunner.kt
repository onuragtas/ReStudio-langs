package dev.restudio.data.backup

import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Runs a native tool. The calls block, so do not call them on the EDT. The runner writes the secret files of the command
 * into a private temporary folder and deletes the folder at the end.
 */
object NativeRunner {
  private const val POLL_MILLIS = 200L
  private const val VERSION_SECONDS = 10L

  /** Makes a private temporary folder for the option files of a command. */
  fun tempFolder(): Path {
    val posix = FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
    return if (posix) Files.createTempDirectory("restudio-backup", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
    else Files.createTempDirectory("restudio-backup")
  }

  /**
   * Runs [command]. [stdin] goes to the standard input of the tool when [NativeCommand.stdinFromFile] is set; the standard
   * output goes to [stdout] when [NativeCommand.stdoutToFile] is set. Each line of the error output goes to [log].
   * When [cancelled] gives true, the runner kills the tool and its child processes. Gives the exit code of the tool, or
   * null after a cancel.
   */
  fun run(command: NativeCommand, stdin: InputStream?, stdout: OutputStream?, cancelled: () -> Boolean, log: (String) -> Unit): Int? {
    try {
      writeSecrets(command.secretFiles)
      val builder = ProcessBuilder(command.args)
      builder.environment().putAll(command.env)
      if (!command.stdinFromFile) builder.redirectInput(ProcessBuilder.Redirect.from(nullFile()))
      if (!command.stdoutToFile) builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
      val process = builder.start()
      val pumps = mutableListOf<Thread>()
      pumps += thread(name = "restudio-backup-stderr", isDaemon = true) {
        process.errorStream.bufferedReader().useLines { lines -> lines.forEach { if (it.isNotBlank()) log(it) } }
      }
      if (command.stdoutToFile && stdout != null) {
        pumps += thread(name = "restudio-backup-stdout", isDaemon = true) { process.inputStream.use { it.copyTo(stdout) } }
      }
      if (command.stdinFromFile && stdin != null) {
        thread(name = "restudio-backup-stdin", isDaemon = true) {
          runCatching { process.outputStream.use { stdin.copyTo(it) } }
        }
      }
      while (!process.waitFor(POLL_MILLIS, TimeUnit.MILLISECONDS)) {
        if (cancelled()) {
          process.descendants().forEach { it.destroyForcibly() }
          process.destroyForcibly()
          process.waitFor()
          pumps.forEach { it.join(POLL_MILLIS) }
          return null
        }
      }
      pumps.forEach { it.join() }
      return process.exitValue()
    }
    finally {
      command.secretFiles.keys.forEach { Files.deleteIfExists(it) }
    }
  }

  /** The output of `<tool> --version`, or null when the tool does not start. */
  fun version(tool: Path): ToolVersion? = runCatching {
    val process = ProcessBuilder(tool.toString(), "--version").redirectErrorStream(true).redirectInput(ProcessBuilder.Redirect.from(nullFile())).start()
    val output = process.inputStream.bufferedReader().readText()
    if (!process.waitFor(VERSION_SECONDS, TimeUnit.SECONDS)) process.destroyForcibly()
    ToolVersion.parse(output)
  }.getOrNull()

  private fun writeSecrets(files: Map<Path, String>) {
    val posix = FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
    for ((path, text) in files) {
      if (posix) Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
      else Files.createFile(path)
      Files.writeString(path, text)
    }
  }

  private fun nullFile() = java.io.File(if (System.getProperty("os.name").startsWith("Windows")) "NUL" else "/dev/null")
}
