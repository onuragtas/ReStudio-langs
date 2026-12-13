package dev.restudio.data.ui

import java.net.ServerSocket
import java.net.Socket

/** Starts and removes the test containers of the UI tests. */
object Docker {
  fun freePort(): Int = ServerSocket(0).use { it.localPort }

  fun run(vararg args: String, check: Boolean = true): String {
    val process = ProcessBuilder(listOf("docker") + args).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    val code = process.waitFor()
    if (check && code != 0) error("docker ${args.joinToString(" ")} failed: $output")
    return output
  }

  fun waitForPort(port: Int, seconds: Int = 90) {
    val end = System.currentTimeMillis() + seconds * 1000L
    while (runCatching { Socket("127.0.0.1", port).close() }.isFailure) {
      check(System.currentTimeMillis() < end) { "The port $port did not open" }
      Thread.sleep(500)
    }
  }

  /** Repeats [block] until it works. A server opens its port before it is ready. */
  fun <T> retry(seconds: Int = 60, block: () -> T): T {
    val end = System.currentTimeMillis() + seconds * 1000L
    while (true) {
      try {
        return block()
      }
      catch (e: Exception) {
        if (System.currentTimeMillis() > end) throw e
        Thread.sleep(1000)
      }
    }
  }

  /** Runs [block] and removes the container [name] after it. */
  fun <T> cleanup(name: String, block: () -> T): T {
    run("rm", "-f", name, check = false)
    try {
      return block()
    }
    finally {
      run("rm", "-f", name, check = false)
    }
  }
}
