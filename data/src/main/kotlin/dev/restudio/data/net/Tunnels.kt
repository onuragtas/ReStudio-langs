package dev.restudio.data.net

import dev.restudio.data.DataBundle
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.ssh.SshTunnel
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/** How the IDE reaches the server, apart from an SSH tunnel. With a proxy and an SSH tunnel, the SSH server is behind the proxy. */
enum class NetworkRoute(val key: String) {
  DIRECT("direct"), SOCKS("socks"), HTTP("http"), KUBERNETES("kubernetes"), AWS_SSM("ssm");

  val isProxy: Boolean get() = this == SOCKS || this == HTTP
}

/** A port on this computer that goes to the server. */
interface Tunnel : AutoCloseable {
  val localPort: Int
}

object Tunnels {
  /** Opens the tunnel of [config], or gives null for a direct connection. The call blocks. */
  fun open(config: ConnectionConfig, sshSecret: String?, proxyPassword: String?): Tunnel? {
    val proxy = if (config.route.isProxy) ProxyAddress(config.route, config.proxyHost.trim(), config.proxyPort, config.proxyUser.trim(), proxyPassword.orEmpty()) else null
    return when {
      config.usesSsh -> SshTunnel.open(config, sshSecret, config.host, config.port, proxy)
      proxy != null -> ProxyForward(proxy, config.host, config.port)
      config.route == NetworkRoute.KUBERNETES -> ProcessTunnel.kubernetes(config)
      config.route == NetworkRoute.AWS_SSM -> ProcessTunnel.ssm(config)
      else -> null
    }
  }
}

/** A tunnel that a command line tool holds open. The tool ends with the session. */
class ProcessTunnel private constructor(private val process: Process, override val localPort: Int) : Tunnel {
  override fun close() = stop(process)

  companion object {
    private const val SECONDS = 30L
    private val FORWARDING = Regex("""Forwarding from 127\.0\.0\.1:(\d+)""")

    fun kubernetes(config: ConnectionConfig): Tunnel = start(kubernetesArgs(config), 0)

    fun ssm(config: ConnectionConfig): Tunnel {
      val port = java.net.ServerSocket(0).use { it.localPort }
      return start(ssmArgs(config, port), port)
    }

    /** `kubectl` selects a free local port and prints it. */
    fun kubernetesArgs(config: ConnectionConfig): List<String> = buildList {
      add("kubectl")
      if (config.kubeConfig.isNotBlank()) add("--kubeconfig=${config.kubeConfig.trim()}")
      if (config.kubeContext.isNotBlank()) add("--context=${config.kubeContext.trim()}")
      if (config.kubeNamespace.isNotBlank()) add("--namespace=${config.kubeNamespace.trim()}")
      addAll(listOf("port-forward", "--address=127.0.0.1", config.kubeResource.trim().let { if ('/' in it) it else "service/$it" }, ":${config.port}"))
    }

    fun ssmArgs(config: ConnectionConfig, localPort: Int): List<String> =
      listOf("aws", "ssm", "start-session", "--target", config.awsTarget.trim(), "--document-name", "AWS-StartPortForwardingSessionToRemoteHost",
             "--parameters", "host=${config.host.trim()},portNumber=${config.port},localPortNumber=$localPort") + awsOptions(config)

    fun awsOptions(config: ConnectionConfig): List<String> = buildList {
      if (config.awsProfile.isNotBlank()) addAll(listOf("--profile", config.awsProfile.trim()))
      if (config.awsRegion.isNotBlank()) addAll(listOf("--region", config.awsRegion.trim()))
    }

    private fun start(args: List<String>, knownPort: Int): Tunnel {
      val process = CommandTool.start(args)
      val text = StringBuffer()
      val ready = CompletableFuture<Int>()
      thread(name = "ReStudio tunnel", isDaemon = true) {
        process.inputStream.bufferedReader().useLines { lines ->
          for (line in lines) {
            // The output must go on, because a full pipe stops the tool. The text of a long session is not necessary.
            if (text.length < 4000) text.append(line).append('\n')
            FORWARDING.find(line)?.let { ready.complete(it.groupValues[1].toInt()) }
            if (knownPort != 0 && line.startsWith("Waiting for connections")) ready.complete(knownPort)
          }
        }
        ready.completeExceptionally(IllegalStateException(text.trim().toString()))
      }
      try {
        return ProcessTunnel(process, ready.get(SECONDS, TimeUnit.SECONDS))
      }
      catch (e: Exception) {
        stop(process)
        if (e is InterruptedException) throw e
        if (e !is ExecutionException && e !is TimeoutException) throw e
        throw IllegalStateException(DataBundle.message("net.error.tool", args.first(), text.trim().toString().ifEmpty { DataBundle.message("net.error.timeout", SECONDS) }))
      }
    }

    /** `aws` starts a plugin that holds the connection, so the child processes end too. */
    private fun stop(process: Process) {
      process.descendants().forEach { it.destroy() }
      process.destroy()
    }
  }
}
