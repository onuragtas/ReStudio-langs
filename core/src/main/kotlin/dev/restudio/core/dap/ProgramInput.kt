package dev.restudio.core.dap

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.io.NioFiles
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The input of the debugged program. The user types it in the console.
 *
 * An adapter on the standard streams gives no input to the program, because its own input has the messages of the IDE.
 * So the program reads a named pipe, and the console writes to it.
 */
class ProgramInput {
  private var directory: Path? = null
  private var pipe: RandomAccessFile? = null

  /** Arguments of `/bin/sh` that start the command after them with this input. `exec` keeps the process ID. */
  val shellArguments: List<String> get() = listOf("-c", "exec \"$0\" \"$@\" < '${path()}'")

  /** As [shellArguments], for an adapter that does not tell the exit code of the program. [exitCode] gives it. */
  val reportingShellArguments: List<String>
    get() = listOf("-c", "\"$0\" \"$@\" < '${path()}'; code=$?; echo \$code > '${codeFile()}'; exit \$code")

  /** The exit code of a program that started with [reportingShellArguments], or null when the program did not end by itself. */
  internal val exitCode: Int? get() = directory?.let { runCatching { Files.readString(codeFile()).trim().toInt() }.getOrNull() }

  /** The start of a command line with [reportingShellArguments], as js-debug prints it. */
  internal val shellText: String? get() = directory?.let { "$SHELL -c ${reportingShellArguments[1]} " }

  private fun path(): Path = checkNotNull(directory).resolve("input")

  private fun codeFile(): Path = checkNotNull(directory).resolve("code")

  /** Makes the pipe. It is false when this computer has no named pipes. Then the program has no input. */
  @Synchronized
  internal fun open(): Boolean {
    if (pipe != null) return true
    return try {
      directory = Files.createTempDirectory("restudio-debug")
      val process = ProcessBuilder("mkfifo", path().toString()).redirectErrorStream(true).start()
      if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0) throw IOException("mkfifo failed")
      // With "r" or "w", this would wait for the program. The program also never sees an end of the input before the session ends.
      pipe = RandomAccessFile(path().toFile(), "rw")
      true
    }
    catch (e: IOException) {
      logger<ProgramInput>().warn("The debugged program gets no input", e)
      close()
      false
    }
  }

  @Synchronized
  internal fun close() {
    runCatching { pipe?.close() }
    pipe = null
    directory?.let { runCatching { NioFiles.deleteRecursively(it) } }
    directory = null
  }

  /** Writes to the program. It writes nothing when the pipe is not open, for example in a session that attached to a process. */
  internal val stream: OutputStream = object : OutputStream() {
    override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
      synchronized(this@ProgramInput) { pipe?.write(bytes, offset, length) }
    }
  }

  companion object {
    const val SHELL: String = "/bin/sh"
  }
}
