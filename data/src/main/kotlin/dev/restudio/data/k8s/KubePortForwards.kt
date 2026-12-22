package dev.restudio.data.k8s

import com.intellij.execution.configurations.PtyCommandLine
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.KillableProcessHandler
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.execution.ui.RunContentManager
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.restudio.data.DataBundle
import java.io.File
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * The port forwards of `kubectl` that the IDE started. They stop when the user stops them or when the project closes.
 */
@Service(Service.Level.PROJECT)
class KubePortForwards : Disposable {
  data class Forward(
    val connectionId: String,
    val namespace: String?,
    /** The target of `kubectl port-forward`, for example pod/web-1 or service/web. */
    val target: String,
    val local: Int,
    val remote: Int,
    val started: Instant,
    internal val process: Process,
  ) {
    val alive: Boolean get() = process.isAlive
  }

  val forwards = CopyOnWriteArrayList<Forward>()

  /**
   * Starts `kubectl port-forward` and waits until it listens. A [local] port of 0 lets `kubectl` take a free port. The
   * forward listens only on 127.0.0.1.
   */
  fun start(kubectl: Kubectl, connectionId: String, namespace: String?, target: String, local: Int, remote: Int): Forward {
    val errors = File.createTempFile("restudio-port-forward", ".txt").apply { deleteOnExit() }
    val args = listOf("port-forward", "--address", "127.0.0.1") + (namespace?.let { listOf("-n", it) } ?: emptyList()) + listOf(target, "$local:$remote")
    val process = ProcessBuilder(kubectl.command(args)).redirectError(errors).start()
    val reader = process.inputStream.bufferedReader()
    val first = java.util.concurrent.CompletableFuture.supplyAsync { reader.readLine() }
    val line = runCatching { first.get(30, TimeUnit.SECONDS) }.getOrNull()
    val port = line?.let { Regex("""127\.0\.0\.1:(\d+)""").find(it)?.groupValues?.get(1)?.toInt() }
    if (port == null) {
      process.destroyForcibly()
      throw IllegalStateException(errors.readText().trim().ifEmpty { DataBundle.message("k8s.forward.failed") })
    }
    // kubectl writes a line for each connection; the reader keeps the pipe empty.
    Thread({ runCatching { reader.forEachLine { } } }, "ReStudio port forward $target").apply { isDaemon = true }.start()
    return Forward(connectionId, namespace, target, port, remote, Instant.now(), process).also { forwards += it }
  }

  fun stop(forward: Forward) {
    forward.process.destroy()
    forwards.remove(forward)
  }

  fun of(connectionId: String): List<Forward> = forwards.filter { it.connectionId == connectionId }

  override fun dispose() {
    forwards.forEach { it.process.destroy() }
    forwards.clear()
  }

  companion object {
    fun getInstance(project: Project): KubePortForwards = project.service()

    /**
     * Opens a terminal in the Run tool window with `kubectl exec -it` into [pod]. The shell is bash when the container
     * has it, or else sh.
     */
    fun openTerminal(project: Project, kubectl: Kubectl, namespace: String?, pod: String, container: String?) {
      val args = listOf("exec", "-it") + (namespace?.let { listOf("-n", it) } ?: emptyList()) + listOf(pod) +
                 (container?.let { listOf("-c", it) } ?: emptyList()) + listOf("--", "sh", "-c", "command -v bash >/dev/null 2>&1 && exec bash || exec sh")
      val command = PtyCommandLine(kubectl.command(args)).withInitialColumns(160).withInitialRows(40)
      val handler = KillableProcessHandler(command)
      val console = com.intellij.terminal.TerminalExecutionConsoleBuilder(project).build().also { it.attachToProcess(handler) }
      val title = DataBundle.message("k8s.terminal.title", pod + (container?.let { "/$it" } ?: ""))
      val descriptor = RunContentDescriptor(console, handler, console.component, title)
      RunContentManager.getInstance(project).showRunContent(DefaultRunExecutor.getRunExecutorInstance(), descriptor)
      handler.startNotify()
    }
  }
}
