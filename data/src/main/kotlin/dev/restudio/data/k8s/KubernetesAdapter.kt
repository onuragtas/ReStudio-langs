package dev.restudio.data.k8s

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.restudio.data.DataBundle
import dev.restudio.data.api.CompletionModel
import dev.restudio.data.api.DataAdapter
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.model.ConnectionConfig

/**
 * Connects to a Kubernetes cluster through `kubectl`, with the kubeconfig, the context and the namespace of the
 * connection. The tree shows the namespaces, the kinds of resources in them and the resources, and the cluster
 * resources. The console runs `kubectl` commands; a `get` gives a table.
 */
class KubernetesAdapter : DataAdapter {
  /**
   * The password slot of a Kubernetes connection holds a pasted kubeconfig, when the user pasted one. It then wins
   * against the kubeconfig file.
   */
  override fun connect(config: ConnectionConfig, password: String?): DataSession {
    val pasted = password?.takeIf { it.isNotBlank() }?.let(KubeconfigFiles::write)
    try {
      return connect(config, pasted)
    }
    catch (e: Exception) {
      pasted?.delete()
      throw e
    }
  }

  private fun connect(config: ConnectionConfig, pasted: java.io.File?): DataSession {
    val kubectl = Kubectl(pasted?.path ?: config.kubeConfig.trim(), config.kubeContext.trim())
    val version = kubectl.json(listOf("version", "--request-timeout=20s"), 30)
    val server = version.obj("serverVersion").str("gitVersion")
    val namespace = config.kubeNamespace.trim().ifEmpty {
      runCatching { kubectl.run(listOf("config", "view", "--minify", "-o", "jsonpath={..namespace}"), 10).trim() }.getOrNull().orEmpty().ifEmpty { "default" }
    }
    return KubernetesSession(kubectl, namespace, server, pasted)
  }
}

class KubernetesSession(val kubectl: Kubectl, val namespace: String, val version: String, private val pasted: java.io.File? = null) : DataSession {
  override val consoleExtension: String = "kubectl"

  override fun children(parent: DataNode?): List<DataNode> = when {
    parent == null -> listOf(
      DataNode(NodeKind.FOLDER, DataBundle.message("k8s.node.namespaces"), mapOf(GROUP to NAMESPACES)),
      DataNode(NodeKind.FOLDER, DataBundle.message("k8s.node.cluster"), mapOf(GROUP to CLUSTER), detail = version),
      DataNode(NodeKind.VIEW, DataBundle.message("k8s.node.forwards"), mapOf(FORWARDS to "all"), leaf = true),
    )
    parent.path[GROUP] == NAMESPACES -> namespaces().map { name ->
      DataNode(NodeKind.FOLDER, name, mapOf(NS to name), detail = if (name == namespace) DataBundle.message("k8s.namespace.current") else null)
    }
    parent.path[GROUP] == CLUSTER -> listOf(KubeKind.NODE, KubeKind.PV, KubeKind.NAMESPACE).map { kind ->
      DataNode(NodeKind.VIEW, kind.title, mapOf(KIND to kind.name), leaf = kind == KubeKind.NAMESPACE)
    }
    parent.path.containsKey(NS) && !parent.path.containsKey(KIND) -> KubeKind.entries.filter { it.namespaced }.map { kind ->
      DataNode(NodeKind.VIEW, kind.title, mapOf(NS to parent.path.getValue(NS), KIND to kind.name), leaf = kind == KubeKind.EVENT)
    }
    parent.path.containsKey(KIND) && !parent.path.containsKey(NAME) -> {
      val kind = KubeKind.valueOf(parent.path.getValue(KIND))
      val ns = parent.path[NS]
      kubectl.items(kind.resource, if (kind.namespaced) ns else null).sortedBy { it.obj("metadata").str("name") }.map { item ->
        val name = item.obj("metadata").str("name")
        DataNode(NodeKind.VIEW, name, parent.path + (NAME to name), runCatching { kind.summary(item) }.getOrNull(), leaf = true)
      }
    }
    else -> emptyList()
  }

  /** The namespaces. A user who cannot list them sees the namespace of the connection. */
  fun namespaces(): List<String> = runCatching {
    kubectl.items("namespaces", null).map { it.obj("metadata").str("name") }.sorted()
  }.getOrElse { listOf(namespace) }

  /** The JSON of one resource. */
  fun item(kind: KubeKind, namespace: String?, name: String): JsonObject =
    kubectl.json(listOf("get", kind.resource, name) + (if (kind.namespaced && namespace != null) listOf("-n", namespace) else emptyList()))

  fun describe(kind: KubeKind, namespace: String?, name: String): String =
    kubectl.run(listOf("describe", kind.resource, name) + (if (kind.namespaced && namespace != null) listOf("-n", namespace) else emptyList()))

  /** The events of the namespace, or of one object, the newest first. */
  fun events(namespace: String?, kind: KubeKind? = null, name: String? = null, warningsOnly: Boolean = false): List<JsonObject> {
    val selectors = buildList {
      if (kind != null && name != null) {
        add("involvedObject.name=$name")
        add("involvedObject.kind=${kindName(kind)}")
      }
      if (warningsOnly) add("type=Warning")
    }
    val args = mutableListOf("get", "events")
    args += if (namespace == null) listOf("--all-namespaces") else listOf("-n", namespace)
    if (selectors.isNotEmpty()) args += listOf("--field-selector", selectors.joinToString(","))
    return kubectl.json(args).getAsJsonArray("items")?.map { it.asJsonObject }.orEmpty()
      .sortedByDescending { it.str("lastTimestamp").ifEmpty { it.str("eventTime") }.ifEmpty { it.obj("metadata").str("creationTimestamp") } }
  }

  /** The CPU and memory of the pods of [namespace] or of the nodes, from the metrics server. Null when the cluster has none. */
  fun top(kind: KubeKind, namespace: String?): Map<String, Pair<String, String>>? = runCatching {
    val args = if (kind == KubeKind.NODE) listOf("top", "nodes", "--no-headers") else listOf("top", "pods", "--no-headers") + (namespace?.let { listOf("-n", it) } ?: emptyList())
    kubectl.run(args, 30).lines().filter { it.isNotBlank() }.associate { line ->
      val parts = line.trim().split(Regex("\\s+"))
      parts[0] to (parts.getOrElse(1) { "" } to parts.getOrElse(if (kind == KubeKind.NODE) 3 else 2) { "" })
    }
  }.getOrNull()

  /** Runs a `kubectl` command of the console. A `get` gives a table; the other commands give their text. */
  override fun execute(text: String): QueryResult {
    val started = System.nanoTime()
    val args = withNamespace(split(text.trim().removePrefix("kubectl").trim()))
    if (args.isEmpty()) return QueryResult.Message("", 0)
    val millis = { (System.nanoTime() - started) / 1_000_000 }
    val output = args.indexOf("-o").takeIf { it >= 0 } ?: args.indexOfFirst { it.startsWith("-o=") || it.startsWith("--output") }.takeIf { it >= 0 }
    if (args[0] == "get" && output == null && args.size >= 2) {
      val kind = KubeKind.of(args[1].substringBefore('/').substringBefore('.'))
      val items = JsonParser.parseString(kubectl.run(args + listOf("-o", "json"))).asJsonObject.let { json ->
        json.getAsJsonArray("items")?.map { it.asJsonObject } ?: listOf(json)
      }
      if (kind != null) {
        val all = args.contains("-A") || args.contains("--all-namespaces")
        val columns = (if (all && kind.namespaced) listOf("NAMESPACE") else emptyList()) + kind.columns
        val rows = items.map { item -> (if (all && kind.namespaced) listOf(item.obj("metadata").str("namespace")) else emptyList()) + kind.row(item) }
        return QueryResult.Table(columns, rows, false, millis())
      }
      return QueryResult.Table(listOf("KIND", "NAMESPACE", "NAME", "AGE"),
                               items.map { listOf(it.str("kind"), it.obj("metadata").str("namespace"), it.obj("metadata").str("name"), Kube.age(it.obj("metadata").str("creationTimestamp"))) },
                               false, millis())
    }
    val result = kubectl.run(args, 120)
    return QueryResult.Message(result.trimEnd().ifEmpty { DataBundle.message("k8s.console.done") }, millis())
  }

  /** [args] with the namespace of the connection, when the command names no namespace and works in one. */
  fun withNamespace(args: List<String>): List<String> {
    if (args.isEmpty() || args[0] in GLOBAL) return args
    val named = args.any { it == "-n" || it.startsWith("-n=") || it.startsWith("--namespace") || it == "-A" || it == "--all-namespaces" }
    return if (named) args else args + listOf("-n", namespace)
  }

  override fun completionModel(): CompletionModel = CompletionModel()

  override fun previewQuery(node: DataNode): String? {
    val kind = node.path[KIND]?.let(KubeKind::valueOf) ?: return null
    val ns = node.path[NS]?.let { " -n $it" }.orEmpty()
    return node.path[NAME]?.let { "describe ${kind.resource} $it$ns" } ?: "get ${kind.resource}$ns"
  }

  override fun isAlive(): Boolean = runCatching { kubectl.run(listOf("version", "--request-timeout=5s"), 10) }.isSuccess

  override fun cancel() = kubectl.cancel()

  override fun close() {
    pasted?.delete()
  }

  companion object {
    const val NS = "k8sNamespace"
    const val KIND = "k8sKind"
    const val NAME = "k8sName"
    const val FORWARDS = "k8sForwards"
    private const val GROUP = "k8sGroup"
    private const val NAMESPACES = "namespaces"
    private const val CLUSTER = "cluster"

    /** The commands that work without a namespace. */
    private val GLOBAL = setOf("config", "version", "api-resources", "api-versions", "cluster-info", "explain", "completion", "plugin")

    /** The commands of the console that only read. Another command counts as a change. */
    val READS = setOf("get", "describe", "logs", "top", "explain", "api-resources", "api-versions", "version", "cluster-info", "events", "diff", "auth")

    /** True when the console line [line] only reads. `rollout status` and `rollout history` read; `config` reads only its views. */
    fun isRead(line: String): Boolean {
      val args = split(line.trim().removePrefix("kubectl").trim())
      val verb = args.firstOrNull() ?: return true
      return when (verb) {
        in READS -> true
        "rollout" -> args.getOrNull(1) in setOf("status", "history")
        "config" -> args.getOrNull(1) in setOf("view", "get-contexts", "current-context", "get-clusters", "get-users")
        else -> false
      }
    }

    /** The kind as the involvedObject of an event names it, for example Deployment. */
    fun kindName(kind: KubeKind): String = when (kind) {
      KubeKind.HPA -> "HorizontalPodAutoscaler"
      KubeKind.PVC -> "PersistentVolumeClaim"
      KubeKind.PV -> "PersistentVolume"
      KubeKind.CONFIGMAP -> "ConfigMap"
      KubeKind.STATEFULSET -> "StatefulSet"
      KubeKind.DAEMONSET -> "DaemonSet"
      KubeKind.REPLICASET -> "ReplicaSet"
      KubeKind.CRONJOB -> "CronJob"
      else -> kind.name.lowercase().replaceFirstChar { it.uppercase() }
    }

    /** The words of a command line; quotes keep spaces in a word. */
    fun split(text: String): List<String> {
      val words = mutableListOf<String>()
      val current = StringBuilder()
      var quote: Char? = null
      var started = false
      for (c in text) {
        when {
          quote != null && c == quote -> quote = null
          quote != null -> current.append(c)
          c == '"' || c == '\'' -> { quote = c; started = true }
          c.isWhitespace() -> if (started || current.isNotEmpty()) { words += current.toString(); current.clear(); started = false }
          else -> { current.append(c); started = true }
        }
      }
      if (started || current.isNotEmpty()) words += current.toString()
      return words
    }

    /** [item] as YAML, cleaned and with the values of a secret hidden. */
    fun yaml(item: JsonObject, showSecrets: Boolean = false): String {
      val clean = Kube.clean(item).let { if (showSecrets) it else Kube.redact(it) }
      val json = GsonBuilder().disableHtmlEscaping().create().toJson(clean)
      @Suppress("UNCHECKED_CAST")
      val value = org.yaml.snakeyaml.Yaml().load<Any>(json)
      val options = org.yaml.snakeyaml.DumperOptions().apply {
        defaultFlowStyle = org.yaml.snakeyaml.DumperOptions.FlowStyle.BLOCK
        indent = 2
        isPrettyFlow = true
      }
      return org.yaml.snakeyaml.Yaml(options).dump(value)
    }
  }
}
