package dev.restudio.data.consul

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import java.nio.file.Files
import java.nio.file.Path

/** Asks Git about its ignored files. The IDE knows them too, but only after it found the repository of the project. */
object GitIgnore {
  private const val TIMEOUT_MILLIS = 10_000

  /**
   * The files of [paths] below [folder] that Git does not ignore. The list is empty outside of a repository and without
   * Git. The call blocks.
   */
  fun notIgnored(folder: Path, paths: List<String>): List<String> {
    if (!Files.isDirectory(folder)) return emptyList()
    val command = GeneralCommandLine("git", "check-ignore", "-z", "--stdin").withWorkingDirectory(folder)
    val input = paths.joinToString("") { it + "\u0000" }
    val output = runCatching {
      val process = command.createProcess()
      process.outputStream.use { it.write(input.toByteArray()) }
      CapturingProcessHandler(process, Charsets.UTF_8, command.commandLineString).runProcess(TIMEOUT_MILLIS)
    }.getOrNull() ?: return emptyList()
    // 0 is "some files are ignored", 1 is "no file is ignored". The other codes are errors, for example no repository.
    if (output.isTimeout || output.exitCode !in 0..1) return emptyList()
    val ignored = output.stdout.split('\u0000').toSet()
    return paths.filter { it !in ignored }
  }
}
