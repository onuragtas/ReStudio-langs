package dev.restudio.data.ai.mcp

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.restudio.data.ai.AiSettings
import dev.restudio.data.ai.mcp.McpToolProvider.Companion.props
import dev.restudio.data.ai.mcp.McpToolProvider.Companion.schema
import dev.restudio.data.ai.mcp.McpToolProvider.Companion.text
import dev.restudio.data.ai.mcp.McpToolProvider.Companion.tool
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * The Kubernetes tools of the MCP server. They run `kubectl` with the kubeconfig of the user, and only read: the
 * contexts, the pods and the logs of a pod. The user turns them off in the AI settings.
 */
class McpKubernetesTools(
  private val kubectl: () -> String? = ::findKubectl,
  private val enabled: () -> Boolean = { AiSettings.mcpKubernetes },
  /** The kubeconfig file. Null means the kubeconfig of the user. */
  private val kubeconfig: String? = null,
) : McpToolProvider {
  override val names: Set<String> = setOf("k8s_contexts", "k8s_pods", "k8s_pod_logs")

  override fun definitions(): List<JsonObject> {
    val context = schema("string", "The kubeconfig context. The default is the current context.")
    val namespace = schema("string", "The namespace. The default is the namespace of the context.")
    return listOf(
      tool("k8s_contexts", "Lists the Kubernetes contexts of the kubeconfig of the user, with the current context.", props()),
      tool("k8s_pods", "Lists the pods with their phase, ready containers, restarts, age and node.",
           props("context" to context, "namespace" to namespace,
                 "selector" to schema("string", "A label selector, such as app=orders."),
                 "all_namespaces" to schema("boolean", "Lists the pods of all namespaces."))),
      tool("k8s_pod_logs", "Gives the last log lines of a pod, or of a workload such as deployment/orders. " +
           "previous gives the log of the container before its last restart, for a crash.",
           props("context" to context, "namespace" to namespace,
                 "pod" to schema("string", "The pod, or a workload such as deployment/orders or job/import."),
                 "container" to schema("string", "The container. The default is the first container."),
                 "since" to schema("string", "Only the lines of this last time, such as 10m or 2h."),
                 "tail" to schema("integer", "The number of last lines. The default is $DEFAULT_TAIL, the maximum $MAX_TAIL."),
                 "grep" to schema("string", "Gives only the lines that contain this text. The case is ignored."),
                 "previous" to schema("boolean", "The log of the container before its last restart.")),
           "pod"),
    )
  }

  override fun call(name: String, arguments: JsonObject): JsonElement {
    if (!enabled()) throw McpToolError("The Kubernetes tools are off in the ReStudio | Data AI settings.")
    val base = target(arguments)
    return when (name) {
      "k8s_contexts" -> {
        val contexts = run(listOf("config", "get-contexts", "-o", "name")).lines().map { it.trim() }.filter { it.isNotEmpty() }
        val current = runCatching { run(listOf("config", "current-context")).trim() }.getOrNull()
        JsonObject().apply {
          add("contexts", JsonArray().apply { contexts.forEach(::add) })
          current?.let { addProperty("current", it) }
        }
      }
      "k8s_pods" -> {
        val args = base + listOf("get", "pods", "-o", "json") +
                   (if (arguments.get("all_namespaces")?.asBoolean == true) listOf("--all-namespaces") else emptyList()) +
                   (text(arguments, "selector")?.let { listOf("-l", it) } ?: emptyList())
        val items = JsonParser.parseString(run(args)).asJsonObject.getAsJsonArray("items").map { it.asJsonObject }
        JsonObject().apply {
          add("pods", JsonArray().apply { items.take(MAX_PODS).forEach { add(pod(it)) } })
          if (items.size > MAX_PODS) addProperty("truncated", true)
        }
      }
      else -> {
        val pod = text(arguments, "pod") ?: throw McpToolError("pod is required.")
        if (pod.startsWith("-")) throw McpToolError("pod is a name, not an option.")
        val tail = (arguments.get("tail")?.asInt ?: DEFAULT_TAIL).coerceIn(1, MAX_TAIL)
        val args = base + listOf("logs", pod, "--tail", tail.toString(), "--timestamps") +
                   (text(arguments, "container")?.let { listOf("-c", it) } ?: emptyList()) +
                   (text(arguments, "since")?.let { listOf("--since", since(it)) } ?: emptyList()) +
                   (if (arguments.get("previous")?.asBoolean == true) listOf("--previous") else emptyList())
        val grep = text(arguments, "grep")
        val lines = run(args).lines().dropLastWhile { it.isEmpty() }.filter { grep == null || it.contains(grep, ignoreCase = true) }
        JsonObject().apply {
          addProperty("pod", pod)
          addProperty("lines", lines.size)
          addProperty("log", lines.joinToString("\n") { if (it.length > MAX_LINE) it.take(MAX_LINE) + "…" else it })
        }
      }
    }
  }

  private fun target(arguments: JsonObject): List<String> =
    (text(arguments, "context")?.let { listOf("--context", it) } ?: emptyList()) +
    (text(arguments, "namespace")?.let { listOf("--namespace", it) } ?: emptyList())

  private fun pod(item: JsonObject): JsonObject {
    val metadata = item.getAsJsonObject("metadata")
    val status = item.getAsJsonObject("status")
    val containers = status?.getAsJsonArray("containerStatuses")?.map { it.asJsonObject }.orEmpty()
    return JsonObject().apply {
      addProperty("pod", metadata.get("name").asString)
      addProperty("namespace", metadata.get("namespace")?.asString)
      addProperty("phase", status?.get("phase")?.asString)
      addProperty("ready", "${containers.count { it.get("ready")?.asBoolean == true }}/${containers.size}")
      addProperty("restarts", containers.sumOf { it.get("restartCount")?.asInt ?: 0 })
      // A waiting reason such as CrashLoopBackOff tells more than the phase.
      containers.firstNotNullOfOrNull { it.getAsJsonObject("state")?.getAsJsonObject("waiting")?.get("reason")?.asString }?.let { addProperty("reason", it) }
      metadata.get("creationTimestamp")?.asString?.let { created ->
        runCatching { Duration.between(Instant.parse(created), Instant.now()) }.getOrNull()?.let { addProperty("age", age(it)) }
      }
      item.getAsJsonObject("spec")?.get("nodeName")?.asString?.let { addProperty("node", it) }
      add("containers", JsonArray().apply { item.getAsJsonObject("spec")?.getAsJsonArray("containers")?.forEach { add(it.asJsonObject.get("name").asString) } })
    }
  }

  private fun run(args: List<String>): String {
    val binary = kubectl() ?: throw McpToolError("kubectl is not installed, or it is not on the PATH.")
    // The errors go to a file, so a full error pipe cannot stop kubectl while the tool reads the output.
    val errors = File.createTempFile("restudio-kubectl", ".txt")
    try {
      val process = ProcessBuilder(listOf(binary) + (kubeconfig?.let { listOf("--kubeconfig", it) } ?: emptyList()) + args).redirectError(errors).start()
      val output = java.util.concurrent.CompletableFuture.supplyAsync { process.inputStream.bufferedReader().readText() }
      if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        throw McpToolError("kubectl did not answer in $TIMEOUT_SECONDS seconds.")
      }
      val text = output.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
      if (process.exitValue() != 0) throw McpToolError("kubectl: " + errors.readText().trim().ifEmpty { "exit code ${process.exitValue()}" }.take(2000))
      return text
    }
    finally {
      errors.delete()
    }
  }

  companion object {
    private const val DEFAULT_TAIL = 200
    private const val MAX_TAIL = 5000
    private const val MAX_LINE = 4000
    private const val MAX_PODS = 500
    private const val TIMEOUT_SECONDS = 60L

    /** kubectl from the PATH, or from a usual folder. An app that starts from the Dock does not get the PATH of the shell. */
    fun findKubectl(): String? =
      (com.intellij.util.EnvironmentUtil.getValue("PATH") ?: System.getenv("PATH")).orEmpty().split(File.pathSeparator)
        .map { File(it, "kubectl") }.firstOrNull { it.canExecute() }?.path
      ?: listOf("/opt/homebrew/bin/kubectl", "/usr/local/bin/kubectl", "/usr/bin/kubectl", System.getProperty("user.home") + "/.rd/bin/kubectl")
        .firstOrNull { File(it).canExecute() }

    private fun since(text: String): String {
      if (!Regex("\\d+[smh]").matches(text.lowercase())) {
        if (Regex("\\d+d").matches(text.lowercase())) return "${text.dropLast(1).toLong() * 24}h"
        throw McpToolError("since is a number and a unit, such as 30s, 10m or 2h.")
      }
      return text.lowercase()
    }

    private fun age(duration: Duration): String = when {
      duration.toDays() > 0 -> "${duration.toDays()}d"
      duration.toHours() > 0 -> "${duration.toHours()}h"
      else -> "${duration.toMinutes()}m"
    }
  }
}
