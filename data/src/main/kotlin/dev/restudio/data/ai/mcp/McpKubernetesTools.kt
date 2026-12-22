package dev.restudio.data.ai.mcp

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.restudio.data.ai.AiSettings
import dev.restudio.data.ai.effectiveAiAccess
import dev.restudio.data.ai.mcp.McpToolProvider.Companion.props
import dev.restudio.data.ai.mcp.McpToolProvider.Companion.schema
import dev.restudio.data.ai.mcp.McpToolProvider.Companion.text
import dev.restudio.data.ai.mcp.McpToolProvider.Companion.tool
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * The Kubernetes tools of the MCP server. They run `kubectl` with the kubeconfig of the user, or with the kubeconfig,
 * the context and the namespace of a Kubernetes connection, and only read: the contexts, the resources, their YAML
 * and `describe`, the events, the logs, the rollouts and the CPU and memory. A secret gives the sizes of its values,
 * never the values. The user turns the tools off in the AI settings.
 */
class McpKubernetesTools(
  private val kubectl: () -> String? = ::findKubectl,
  private val enabled: () -> Boolean = { AiSettings.mcpKubernetes },
  /** The kubeconfig file. Null means the kubeconfig of the user. */
  private val kubeconfig: String? = null,
) : McpToolProvider {
  override val names: Set<String> = setOf("k8s_contexts", "k8s_pods", "k8s_pod_logs", "k8s_resources", "k8s_get", "k8s_describe", "k8s_events",
                                          "k8s_rollout", "k8s_top")

  override fun definitions(): List<JsonObject> {
    val context = schema("string", "The kubeconfig context. The default is the current context.")
    val namespace = schema("string", "The namespace. The default is the namespace of the context.")
    val connection = schema("string", "A Kubernetes connection of the Databases tool window, by id or name. Its kubeconfig, context and namespace apply.")
    val kind = schema("string", "The kind, such as pod, deployment, statefulset, daemonset, job, cronjob, service, ingress, configmap, secret, " +
                                "hpa, pvc, node, namespace or pv. Short names such as deploy, svc and cm work too.")
    val name = schema("string", "The name of the resource.")
    val all = schema("boolean", "All namespaces.")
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
                 "previous" to schema("boolean", "The log of the container before its last restart."), "connection" to connection),
           "pod"),
      tool("k8s_resources", "Lists the resources of one kind as kubectl get does, with the same columns: for pods the ready containers, " +
           "status, restarts, age, IP and node; for deployments the ready replicas, the images and so on.",
           props("connection" to connection, "context" to context, "namespace" to namespace, "kind" to kind,
                 "selector" to schema("string", "A label selector, such as app=orders."), "all_namespaces" to all), "kind"),
      tool("k8s_get", "Gives one resource as YAML, without the managed fields. A secret gives the sizes of its values, not the values.",
           props("connection" to connection, "context" to context, "namespace" to namespace, "kind" to kind, "name" to name), "kind", "name"),
      tool("k8s_describe", "Gives the kubectl describe text of one resource: its state, the conditions, the containers and the last events.",
           props("connection" to connection, "context" to context, "namespace" to namespace, "kind" to kind, "name" to name), "kind", "name"),
      tool("k8s_events", "Lists the events of a namespace or of one resource, the newest first: the reason, such as BackOff, OOMKilling, " +
           "FailedScheduling or Unhealthy, the object and the message.",
           props("connection" to connection, "context" to context, "namespace" to namespace,
                 "kind" to kind, "name" to schema("string", "Only the events of this resource, with kind."),
                 "warnings" to schema("boolean", "Only the warnings."), "all_namespaces" to all)),
      tool("k8s_rollout", "Gives the rollout of a deployment, statefulset or daemonset: the replicas, the conditions, the images, the " +
           "revision history and its ReplicaSets. Use it to see whether a deploy is stuck or which image runs.",
           props("connection" to connection, "context" to context, "namespace" to namespace, "name" to name,
                 "kind" to schema("string", "deployment (the default), statefulset or daemonset.")), "name"),
      tool("k8s_top", "Gives the CPU and memory of the pods or the nodes from the metrics server.",
           props("connection" to connection, "context" to context, "namespace" to namespace,
                 "kind" to schema("string", "pods (the default) or nodes."), "all_namespaces" to all)),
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
      "k8s_resources" -> {
        val kubeKind = kind(arguments)
        val all = arguments.get("all_namespaces")?.asBoolean == true
        val args = base.filter { !(all && it.startsWith("--namespace")) }.let { if (all) dropNamespace(it) else it } +
                   listOf("get", kubeKind.resource, "-o", "json") + (if (all) listOf("--all-namespaces") else emptyList()) +
                   (text(arguments, "selector")?.let { listOf("-l", it) } ?: emptyList())
        val items = JsonParser.parseString(run(args)).asJsonObject.getAsJsonArray("items").map { it.asJsonObject }
        JsonObject().apply {
          addProperty("kind", kubeKind.resource)
          addProperty("total", items.size)
          val columns = (if (all && kubeKind.namespaced) listOf("NAMESPACE") else emptyList()) + kubeKind.columns
          add("columns", JsonArray().apply { columns.forEach(::add) })
          add("rows", JsonArray().apply {
            items.take(MAX_PODS).forEach { item ->
              val row = (if (all && kubeKind.namespaced) listOf(item.getAsJsonObject("metadata").get("namespace")?.asString.orEmpty()) else emptyList()) + kubeKind.row(item)
              add(JsonArray().apply { row.forEach(::add) })
            }
          })
        }
      }
      "k8s_get" -> {
        val kubeKind = kind(arguments)
        val item = JsonParser.parseString(run(base + listOf("get", kubeKind.resource, name(arguments), "-o", "json"))).asJsonObject
        JsonObject().apply { addProperty("yaml", dev.restudio.data.k8s.KubernetesSession.yaml(item).take(MAX_TEXT)) }
      }
      "k8s_describe" -> {
        val kubeKind = kind(arguments)
        val describe = run(base + listOf("describe", kubeKind.resource, name(arguments)))
        // describe shows the keys of a secret with their sizes only.
        JsonObject().apply { addProperty("describe", describe.take(MAX_TEXT)) }
      }
      "k8s_events" -> {
        val all = arguments.get("all_namespaces")?.asBoolean == true
        val selectors = buildList {
          text(arguments, "name")?.let { add("involvedObject.name=$it") }
          text(arguments, "kind")?.let { k -> dev.restudio.data.k8s.KubeKind.of(k)?.let { add("involvedObject.kind=" + dev.restudio.data.k8s.KubernetesSession.kindName(it)) } }
          if (arguments.get("warnings")?.asBoolean == true) add("type=Warning")
        }
        val args = (if (all) dropNamespace(base) + listOf("--all-namespaces") else base) + listOf("get", "events", "-o", "json") +
                   (if (selectors.isNotEmpty()) listOf("--field-selector", selectors.joinToString(",")) else emptyList())
        val items = JsonParser.parseString(run(args)).asJsonObject.getAsJsonArray("items").map { it.asJsonObject }
          .sortedByDescending { it.get("lastTimestamp")?.takeIf { t -> !t.isJsonNull }?.asString ?: it.getAsJsonObject("metadata").get("creationTimestamp")?.asString.orEmpty() }
        JsonObject().apply {
          addProperty("total", items.size)
          add("events", JsonArray().apply {
            items.take(MAX_EVENTS).forEach { event ->
              val row = dev.restudio.data.k8s.KubeKind.EVENT.row(event)
              add(JsonObject().apply {
                addProperty("last_seen", row[0])
                addProperty("type", row[1])
                addProperty("reason", row[2])
                addProperty("object", row[3])
                addProperty("message", row[4])
                if (all) addProperty("namespace", event.getAsJsonObject("metadata").get("namespace")?.asString)
              })
            }
          })
        }
      }
      "k8s_rollout" -> rollout(base, arguments)
      "k8s_top" -> {
        val nodes = text(arguments, "kind")?.lowercase()?.startsWith("node") == true
        val all = arguments.get("all_namespaces")?.asBoolean == true
        val args = (if (all || nodes) dropNamespace(base) else base) + listOf("top", if (nodes) "nodes" else "pods", "--no-headers") +
                   (if (all && !nodes) listOf("--all-namespaces") else emptyList())
        val lines = run(args).lines().filter { it.isNotBlank() }.map { it.trim().split(Regex("\\s+")) }
        JsonObject().apply {
          val columns = when {
            nodes -> listOf("node", "cpu", "cpu_percent", "memory", "memory_percent")
            all -> listOf("namespace", "pod", "cpu", "memory")
            else -> listOf("pod", "cpu", "memory")
          }
          add("columns", JsonArray().apply { columns.forEach(::add) })
          add("rows", JsonArray().apply { lines.take(MAX_PODS).forEach { parts -> add(JsonArray().apply { parts.forEach(::add) }) } })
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

  /**
   * The kubeconfig, context and namespace options of a call: those of the connection when it names one, else the
   * context and namespace of the arguments.
   */
  private fun target(arguments: JsonObject): List<String> {
    val config = text(arguments, "connection")?.let { id ->
      val all = dev.restudio.data.model.DataConnections.getInstance().all.filter { it.kind == dev.restudio.data.model.DataKind.KUBERNETES }
      all.firstOrNull { it.id == id } ?: all.firstOrNull { it.name.equals(id, ignoreCase = true) }
      ?: throw McpToolError("No Kubernetes connection \"$id\". The Kubernetes connections are: ${all.joinToString { it.name }.ifEmpty { "none" }}.")
    }
    if (config != null && !config.effectiveAiAccess.allows(dev.restudio.data.ai.AiAccess.NAMES)) {
      throw McpToolError("The access level of the connection \"${config.name}\" does not allow the AI to read it.")
    }
    val context = text(arguments, "context") ?: config?.kubeContext?.takeIf { it.isNotBlank() }
    val namespace = text(arguments, "namespace") ?: config?.kubeNamespace?.takeIf { it.isNotBlank() }
    // A pasted kubeconfig is in the password safe; it wins against the file, as in the session.
    val pasted = config?.let { dev.restudio.data.model.DataPasswords.get(it.id) }?.takeIf { it.isNotBlank() }
      ?.let { dev.restudio.data.k8s.KubeconfigFiles.forConnection(config.id, it).path }
    return ((pasted ?: config?.kubeConfig?.takeIf { it.isNotBlank() })?.let { listOf("--kubeconfig", it) } ?: emptyList()) +
           (context?.let { listOf("--context", it) } ?: emptyList()) +
           (namespace?.let { listOf("--namespace", it) } ?: emptyList())
  }

  private fun dropNamespace(args: List<String>): List<String> {
    val index = args.indexOf("--namespace")
    return if (index < 0) args else args.filterIndexed { i, _ -> i != index && i != index + 1 }
  }

  private fun kind(arguments: JsonObject): dev.restudio.data.k8s.KubeKind {
    val text = text(arguments, "kind") ?: throw McpToolError("kind is required.")
    return dev.restudio.data.k8s.KubeKind.of(text) ?: throw McpToolError("Unknown kind \"$text\". Use pod, deployment, service, configmap, secret, node and so on.")
  }

  private fun name(arguments: JsonObject): String {
    val name = text(arguments, "name") ?: throw McpToolError("name is required.")
    if (name.startsWith("-")) throw McpToolError("name is a name, not an option.")
    return name
  }

  private fun rollout(base: List<String>, arguments: JsonObject): JsonElement {
    val kind = text(arguments, "kind")?.let { dev.restudio.data.k8s.KubeKind.of(it) } ?: dev.restudio.data.k8s.KubeKind.DEPLOYMENT
    if (kind !in setOf(dev.restudio.data.k8s.KubeKind.DEPLOYMENT, dev.restudio.data.k8s.KubeKind.STATEFULSET, dev.restudio.data.k8s.KubeKind.DAEMONSET)) {
      throw McpToolError("k8s_rollout reads a deployment, a statefulset or a daemonset.")
    }
    val name = name(arguments)
    val item = JsonParser.parseString(run(base + listOf("get", kind.resource, name, "-o", "json"))).asJsonObject
    val history = runCatching { run(base + listOf("rollout", "history", "${kind.resource.removeSuffix("s")}/$name")) }.getOrDefault("")
    val status = runCatching { run(base + listOf("rollout", "status", "${kind.resource.removeSuffix("s")}/$name", "--watch=false")) }.getOrElse { it.message.orEmpty() }
    return JsonObject().apply {
      addProperty("kind", kind.resource)
      addProperty("name", name)
      addProperty("status", status.trim())
      add("summary", JsonArray().apply { dev.restudio.data.ui.KubeOverview.rows(item).forEach { (field, value) -> add("$field: $value") } })
      addProperty("history", history.trim())
      if (kind == dev.restudio.data.k8s.KubeKind.DEPLOYMENT) {
        val uid = item.getAsJsonObject("metadata").get("uid")?.asString
        val sets = JsonParser.parseString(run(base + listOf("get", "replicasets", "-o", "json"))).asJsonObject.getAsJsonArray("items").map { it.asJsonObject }
          .filter { set -> set.getAsJsonObject("metadata").getAsJsonArray("ownerReferences")?.any { it.asJsonObject.get("uid")?.asString == uid } == true }
        add("replicasets", JsonArray().apply {
          sets.sortedByDescending { it.getAsJsonObject("metadata").getAsJsonObject("annotations")?.get("deployment.kubernetes.io/revision")?.asString?.toIntOrNull() ?: 0 }.forEach { set ->
            add(JsonObject().apply {
              val meta = set.getAsJsonObject("metadata")
              addProperty("name", meta.get("name").asString)
              meta.getAsJsonObject("annotations")?.get("deployment.kubernetes.io/revision")?.asString?.let { addProperty("revision", it) }
              val row = dev.restudio.data.k8s.KubeKind.REPLICASET.row(set)
              addProperty("desired", row[1])
              addProperty("ready", row[3])
              addProperty("age", row[4])
              addProperty("images", dev.restudio.data.k8s.Kube.images(set).joinToString())
            })
          }
        })
      }
    }
  }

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
    private const val MAX_TEXT = 30_000
    private const val MAX_EVENTS = 200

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
