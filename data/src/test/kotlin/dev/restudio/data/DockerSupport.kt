package dev.restudio.data

import java.net.ServerSocket
import java.net.Socket

/** Starts and removes the test containers. The tests run only with `-Prestudio.data.docker=true`. */
object DockerSupport {
  val enabled: Boolean get() = System.getProperty("restudio.data.docker") == "true"

  /** A free local port, so that a test does not collide with other containers on the machine. */
  fun freePort(): Int = ServerSocket(0).use { it.localPort }

  fun docker(vararg args: String, check: Boolean = true): String = run(listOf("docker") + args, check)

  fun run(command: List<String>, check: Boolean = true): String {
    val process = ProcessBuilder(command).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    val code = process.waitFor()
    if (check && code != 0) error("${command.joinToString(" ")} failed: $output")
    return output
  }

  fun waitForPort(port: Int, seconds: Int = 90) {
    val end = System.currentTimeMillis() + seconds * 1000L
    while (runCatching { Socket("127.0.0.1", port).close() }.isFailure) {
      check(System.currentTimeMillis() < end) { "The port $port did not open" }
      Thread.sleep(500)
    }
  }

  /** Repeats [block] until it works, for up to [seconds]. A server opens its port before it is ready. */
  fun <T> retry(seconds: Int = 120, block: () -> T): T {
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

  /** Runs [block] and removes the containers and the networks after it. */
  fun <T> cleanup(containers: List<String>, networks: List<String> = emptyList(), block: () -> T): T {
    fun remove() {
      if (containers.isNotEmpty()) docker("rm", "-f", *containers.toTypedArray(), check = false)
      networks.forEach { docker("network", "rm", it, check = false) }
    }
    remove()
    try {
      return block()
    }
    finally {
      remove()
    }
  }
}
