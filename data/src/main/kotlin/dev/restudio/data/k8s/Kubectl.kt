package dev.restudio.data.k8s

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import dev.restudio.data.DataBundle
import dev.restudio.data.ai.mcp.McpKubernetesTools
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Runs `kubectl` with one kubeconfig and one context. `kubectl` does the login of every cluster kind (certificates,
 * tokens, the exec plugins of EKS, GKE and AKS, OIDC), so the IDE needs no Kubernetes client of its own.
 */
class Kubectl(
  /** The kubeconfig file. Empty means the usual one of `kubectl`. */
  val kubeconfig: String,
  /** The context. Empty means the current context of the kubeconfig. */
  val context: String,
  private val binary: () -> String? = McpKubernetesTools::findKubectl,
) {
  @Volatile
  private var running: Process? = null

  /** The options of the kubeconfig and the context, before the command. */
  fun base(): List<String> = buildList {
    add(binary() ?: throw IllegalStateException(DataBundle.message("k8s.error.kubectl")))
    if (kubeconfig.isNotBlank()) addAll(listOf("--kubeconfig", kubeconfig))
    if (context.isNotBlank()) addAll(listOf("--context", context))
  }

  /** Runs `kubectl` with [args] and gives the output. An exit code other than 0 throws the error text of `kubectl`. */
  fun run(args: List<String>, timeoutSeconds: Long = 60, input: String? = null): String {
    val errors = File.createTempFile("restudio-kubectl", ".txt")
    try {
      // The errors go to a file, so a full error pipe cannot stop kubectl while the output is read.
      val process = ProcessBuilder(base() + args).redirectError(errors).start()
      running = process
      if (input != null) process.outputStream.use { it.write(input.toByteArray()) } else process.outputStream.close()
      val output = CompletableFuture.supplyAsync { process.inputStream.bufferedReader().readText() }
      if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        throw IllegalStateException(DataBundle.message("k8s.error.timeout", timeoutSeconds))
      }
      val text = output.get(10, TimeUnit.SECONDS)
      if (process.exitValue() != 0) {
        val message = errors.readText().lineSequence().filterNot { it.startsWith("Warning:") || it.contains("version difference") }.joinToString("\n").trim()
        throw IllegalStateException(message.ifEmpty { "kubectl: exit code ${process.exitValue()}" }.take(4000))
      }
      return text
    }
    finally {
      running = null
      errors.delete()
    }
  }

  fun json(args: List<String>, timeoutSeconds: Long = 60): JsonObject = JsonParser.parseString(run(args + listOf("-o", "json"), timeoutSeconds)).asJsonObject

  /** The items of `kubectl get` for [resource]. */
  fun items(resource: String, namespace: String?, selector: String? = null, timeoutSeconds: Long = 60): List<JsonObject> {
    val args = mutableListOf("get", resource)
    if (namespace == ALL) args += "--all-namespaces" else if (namespace != null) args += listOf("-n", namespace)
    selector?.takeIf { it.isNotBlank() }?.let { args += listOf("-l", it) }
    return json(args, timeoutSeconds).getAsJsonArray("items")?.map { it.asJsonObject }.orEmpty()
  }

  /** A command line for a long process, such as `logs -f`, `port-forward` or `exec -it`. */
  fun command(args: List<String>): List<String> = base() + args

  fun cancel() {
    running?.destroyForcibly()
  }

  companion object {
    /** The namespace value for all namespaces. */
    const val ALL = "*"
  }
}

/**
 * A kind of Kubernetes resource: its name for `kubectl`, whether it belongs to a namespace, and the columns of its
 * list. The columns follow `kubectl get`.
 */
enum class KubeKind(val resource: String, val title: String, val namespaced: Boolean, val group: Group, val hasLogs: Boolean = false) {
  POD("pods", "Pods", true, Group.WORKLOADS, hasLogs = true),
  DEPLOYMENT("deployments", "Deployments", true, Group.WORKLOADS, hasLogs = true),
  STATEFULSET("statefulsets", "StatefulSets", true, Group.WORKLOADS, hasLogs = true),
  DAEMONSET("daemonsets", "DaemonSets", true, Group.WORKLOADS, hasLogs = true),
  REPLICASET("replicasets", "ReplicaSets", true, Group.WORKLOADS),
  JOB("jobs", "Jobs", true, Group.WORKLOADS, hasLogs = true),
  CRONJOB("cronjobs", "CronJobs", true, Group.WORKLOADS),
  SERVICE("services", "Services", true, Group.NETWORK),
  INGRESS("ingresses", "Ingresses", true, Group.NETWORK),
  CONFIGMAP("configmaps", "ConfigMaps", true, Group.CONFIG),
  SECRET("secrets", "Secrets", true, Group.CONFIG),
  HPA("horizontalpodautoscalers", "HorizontalPodAutoscalers", true, Group.CONFIG),
  PVC("persistentvolumeclaims", "PersistentVolumeClaims", true, Group.STORAGE),
  EVENT("events", "Events", true, Group.EVENTS),
  NODE("nodes", "Nodes", false, Group.CLUSTER),
  NAMESPACE("namespaces", "Namespaces", false, Group.CLUSTER),
  PV("persistentvolumes", "PersistentVolumes", false, Group.CLUSTER);

  enum class Group { WORKLOADS, NETWORK, CONFIG, STORAGE, EVENTS, CLUSTER }

  /** The column names of the list. */
  val columns: List<String>
    get() = when (this) {
      POD -> listOf("NAME", "READY", "STATUS", "RESTARTS", "AGE", "IP", "NODE")
      DEPLOYMENT, STATEFULSET -> listOf("NAME", "READY", "UP-TO-DATE", "AVAILABLE", "AGE", "IMAGES")
      DAEMONSET -> listOf("NAME", "DESIRED", "CURRENT", "READY", "AVAILABLE", "AGE")
      REPLICASET -> listOf("NAME", "DESIRED", "CURRENT", "READY", "AGE")
      JOB -> listOf("NAME", "STATUS", "COMPLETIONS", "DURATION", "AGE")
      CRONJOB -> listOf("NAME", "SCHEDULE", "SUSPEND", "ACTIVE", "LAST SCHEDULE", "AGE")
      SERVICE -> listOf("NAME", "TYPE", "CLUSTER-IP", "EXTERNAL-IP", "PORTS", "AGE")
      INGRESS -> listOf("NAME", "CLASS", "HOSTS", "ADDRESS", "AGE")
      CONFIGMAP -> listOf("NAME", "DATA", "AGE")
      SECRET -> listOf("NAME", "TYPE", "DATA", "AGE")
      HPA -> listOf("NAME", "REFERENCE", "TARGETS", "MINPODS", "MAXPODS", "REPLICAS", "AGE")
      PVC -> listOf("NAME", "STATUS", "VOLUME", "CAPACITY", "ACCESS MODES", "STORAGECLASS", "AGE")
      EVENT -> listOf("LAST SEEN", "TYPE", "REASON", "OBJECT", "MESSAGE")
      NODE -> listOf("NAME", "STATUS", "ROLES", "AGE", "VERSION", "INTERNAL-IP")
      NAMESPACE -> listOf("NAME", "STATUS", "AGE")
      PV -> listOf("NAME", "CAPACITY", "ACCESS MODES", "RECLAIM POLICY", "STATUS", "CLAIM", "AGE")
    }

  /** The row of [item] in the list, in the order of [columns]. */
  fun row(item: JsonObject, now: Instant = Instant.now()): List<String> {
    val meta = item.obj("metadata")
    val spec = item.obj("spec")
    val status = item.obj("status")
    val name = meta.str("name")
    val age = Kube.age(meta.str("creationTimestamp"), now)
    return when (this) {
      POD -> {
        val statuses = status.arr("containerStatuses")
        val ready = statuses.count { it.asJsonObject.bool("ready") }
        val restarts = statuses.sumOf { it.asJsonObject.get("restartCount")?.asInt ?: 0 }
        listOf(name, "$ready/${spec.arr("containers").size()}", Kube.podStatus(item), restarts.toString(), age, status.str("podIP"), spec.str("nodeName"))
      }
      DEPLOYMENT, STATEFULSET -> listOf(name, "${status.int("readyReplicas")}/${spec.int("replicas")}", status.int("updatedReplicas").toString(),
                                        status.int("availableReplicas").toString(), age,
                                        spec.obj("template").obj("spec").arr("containers").joinToString(",") { it.asJsonObject.str("image") })
      DAEMONSET -> listOf(name, status.int("desiredNumberScheduled").toString(), status.int("currentNumberScheduled").toString(),
                          status.int("numberReady").toString(), status.int("numberAvailable").toString(), age)
      REPLICASET -> listOf(name, spec.int("replicas").toString(), status.int("replicas").toString(), status.int("readyReplicas").toString(), age)
      JOB -> {
        val done = status.int("succeeded")
        val state = when {
          status.arr("conditions").any { it.asJsonObject.str("type") == "Complete" && it.asJsonObject.str("status") == "True" } -> "Complete"
          status.arr("conditions").any { it.asJsonObject.str("type") == "Failed" && it.asJsonObject.str("status") == "True" } -> "Failed"
          else -> "Running"
        }
        val duration = status.str("startTime").takeIf { it.isNotEmpty() }?.let { start ->
          Kube.duration(Duration.between(Instant.parse(start), status.str("completionTime").takeIf { it.isNotEmpty() }?.let(Instant::parse) ?: now))
        }.orEmpty()
        listOf(name, state, "$done/${spec.get("completions")?.asInt ?: 1}", duration, age)
      }
      CRONJOB -> listOf(name, spec.str("schedule"), spec.bool("suspend").toString(), status.arr("active").size().toString(),
                        Kube.age(status.str("lastScheduleTime"), now).ifEmpty { "<none>" }, age)
      SERVICE -> listOf(name, spec.str("type"), spec.str("clusterIP"),
                        status.obj("loadBalancer").arr("ingress").joinToString(",") { it.asJsonObject.let { i -> i.str("ip").ifEmpty { i.str("hostname") } } }.ifEmpty { "<none>" },
                        spec.arr("ports").joinToString(",") { p -> p.asJsonObject.let { "${it.int("port")}${it.int("nodePort").takeIf { n -> n > 0 }?.let { n -> ":$n" } ?: ""}/${it.str("protocol")}" } },
                        age)
      INGRESS -> listOf(name, spec.str("ingressClassName").ifEmpty { "<none>" },
                        spec.arr("rules").joinToString(",") { it.asJsonObject.str("host").ifEmpty { "*" } },
                        status.obj("loadBalancer").arr("ingress").joinToString(",") { it.asJsonObject.let { i -> i.str("ip").ifEmpty { i.str("hostname") } } }, age)
      CONFIGMAP -> listOf(name, (item.obj("data").size() + item.obj("binaryData").size()).toString(), age)
      SECRET -> listOf(name, item.str("type"), item.obj("data").size().toString(), age)
      HPA -> {
        val target = spec.obj("scaleTargetRef")
        listOf(name, "${target.str("kind")}/${target.str("name")}",
               status.arr("currentMetrics").joinToString(",") { m -> m.asJsonObject.obj("resource").obj("current").let { c -> c.str("averageUtilization").ifEmpty { c.str("averageValue") } } }.ifEmpty { "<unknown>" },
               spec.int("minReplicas").toString(), spec.int("maxReplicas").toString(), status.int("currentReplicas").toString(), age)
      }
      PVC -> listOf(name, status.str("phase"), spec.str("volumeName"), status.obj("capacity").str("storage"),
                    spec.arr("accessModes").joinToString(",") { it.asString }, spec.str("storageClassName"), age)
      EVENT -> {
        val involved = item.obj("involvedObject")
        val last = item.str("lastTimestamp").ifEmpty { item.str("eventTime") }.ifEmpty { meta.str("creationTimestamp") }
        val count = item.get("count")?.takeIf { it is JsonPrimitive }?.asInt ?: 1
        listOf(Kube.age(last, now) + (if (count > 1) " (x$count)" else ""), item.str("type"), item.str("reason"),
               "${involved.str("kind").lowercase()}/${involved.str("name")}", item.str("message").replace('\n', ' '))
      }
      NODE -> {
        val ready = status.arr("conditions").firstOrNull { it.asJsonObject.str("type") == "Ready" }?.asJsonObject?.str("status") == "True"
        val roles = meta.obj("labels").keySet().filter { it.startsWith("node-role.kubernetes.io/") }.map { it.substringAfter('/') }.ifEmpty { listOf("<none>") }
        listOf(name, (if (ready) "Ready" else "NotReady") + if (spec.bool("unschedulable")) ",SchedulingDisabled" else "", roles.joinToString(","), age,
               status.obj("nodeInfo").str("kubeletVersion"), status.arr("addresses").firstOrNull { it.asJsonObject.str("type") == "InternalIP" }?.asJsonObject?.str("address").orEmpty())
      }
      NAMESPACE -> listOf(name, status.str("phase"), age)
      PV -> listOf(name, spec.obj("capacity").str("storage"), spec.arr("accessModes").joinToString(",") { it.asString },
                   spec.str("persistentVolumeReclaimPolicy"), status.str("phase"),
                   spec.obj("claimRef").let { if (it.size() == 0) "" else "${it.str("namespace")}/${it.str("name")}" }, age)
    }
  }

  /** A short state of [item] for the tree: the status of a pod, the ready replicas of a workload. */
  fun summary(item: JsonObject): String? {
    val row = row(item)
    return when (this) {
      POD -> "${row[2]} · ${row[1]}" + (row[3].takeIf { it != "0" }?.let { " · ↻$it" } ?: "")
      DEPLOYMENT, STATEFULSET -> row[1]
      DAEMONSET -> "${row[3]}/${row[1]}"
      JOB -> row[1]
      SERVICE -> "${row[1]} ${row[4]}"
      else -> null
    }
  }

  companion object {
    fun of(name: String): KubeKind? = entries.firstOrNull { it.name.equals(name, ignoreCase = true) || it.resource.equals(name, ignoreCase = true) ||
                                                             it.resource.removeSuffix("s").equals(name, ignoreCase = true) || it.title.equals(name, ignoreCase = true) } ?: when (name.lowercase()) {
      "po" -> POD
      "deploy" -> DEPLOYMENT
      "sts" -> STATEFULSET
      "ds" -> DAEMONSET
      "rs" -> REPLICASET
      "cj" -> CRONJOB
      "svc" -> SERVICE
      "ing" -> INGRESS
      "cm" -> CONFIGMAP
      "pvc" -> PVC
      "ev" -> EVENT
      "no" -> NODE
      "ns" -> NAMESPACE
      "pv" -> PV
      else -> null
    }
  }
}

/** Small readers of the Kubernetes JSON, and the texts of `kubectl`. */
object Kube {
  fun age(timestamp: String, now: Instant = Instant.now()): String {
    if (timestamp.isEmpty()) return ""
    val time = runCatching { Instant.parse(timestamp) }.getOrNull() ?: return ""
    return duration(Duration.between(time, now))
  }

  /** A short duration with the rules of `kubectl` (HumanDuration): 45s, 5m30s, 60m, 3h5m, 20h, 4d5h, 21d, 2y30d. */
  fun duration(duration: Duration): String {
    val seconds = duration.seconds.coerceAtLeast(0)
    val minutes = seconds / 60
    val hours = minutes / 60
    return when {
      seconds < 120 -> "${seconds}s"
      minutes < 10 -> if (seconds % 60 == 0L) "${minutes}m" else "${minutes}m${seconds % 60}s"
      minutes < 180 -> "${minutes}m"
      hours < 8 -> if (minutes % 60 == 0L) "${hours}h" else "${hours}h${minutes % 60}m"
      hours < 48 -> "${hours}h"
      hours < 24 * 8 -> if (hours % 24 == 0L) "${hours / 24}d" else "${hours / 24}d${hours % 24}h"
      hours < 24 * 365 * 2 -> "${hours / 24}d"
      hours < 24 * 365 * 8 -> "${hours / 24 / 365}y${hours / 24 % 365}d"
      else -> "${hours / 24 / 365}y"
    }
  }

  /** The status of a pod as `kubectl get pods` writes it: the waiting or terminated reason, or the phase. */
  fun podStatus(pod: JsonObject): String {
    if (pod.obj("metadata").str("deletionTimestamp").isNotEmpty()) return "Terminating"
    val status = pod.obj("status")
    status.str("reason").takeIf { it.isNotEmpty() }?.let { return it }
    for (container in status.arr("initContainerStatuses")) {
      val state = container.asJsonObject.obj("state")
      state.obj("waiting").str("reason").takeIf { it.isNotEmpty() && it != "PodInitializing" }?.let { return "Init:$it" }
      if (state.obj("terminated").int("exitCode") != 0) return "Init:Error"
    }
    for (container in status.arr("containerStatuses")) {
      val state = container.asJsonObject.obj("state")
      state.obj("waiting").str("reason").takeIf { it.isNotEmpty() }?.let { return it }
      state.obj("terminated").str("reason").takeIf { it.isNotEmpty() }?.let { return it }
    }
    return status.str("phase").ifEmpty { "Unknown" }
  }

  /** [item] without the noise of the server: the managed fields and the last applied configuration. */
  fun clean(item: JsonObject): JsonObject {
    val copy = item.deepCopy()
    copy.obj("metadata").remove("managedFields")
    copy.obj("metadata").obj("annotations").remove("kubectl.kubernetes.io/last-applied-configuration")
    if (copy.obj("metadata").obj("annotations").size() == 0) copy.obj("metadata").remove("annotations")
    return copy
  }

  /** A secret with each value replaced by its size, so that no secret value leaves the cluster by mistake. */
  fun redact(item: JsonObject): JsonObject {
    val copy = item.deepCopy()
    if (copy.str("kind") != "Secret") return copy
    for (field in listOf("data", "stringData")) {
      val data = copy.obj(field)
      for (key in data.keySet().toList()) {
        val value = data.get(key).asString
        val size = if (field == "data") runCatching { java.util.Base64.getDecoder().decode(value).size }.getOrDefault(value.length) else value.length
        data.addProperty(key, DataBundle.message("k8s.secret.hidden", size))
      }
    }
    return copy
  }

  /** The images of the containers of a pod, or of the pod template of a workload. */
  fun images(item: JsonObject): List<String> = containerSpecs(item).map { it.str("image") }

  /** The containers of a pod, or of the pod template of a workload. */
  fun containers(item: JsonObject): List<String> = containerSpecs(item).map { it.str("name") }

  private fun containerSpecs(item: JsonObject): List<JsonObject> {
    val spec = if (item.str("kind") == "Pod") item.obj("spec") else item.obj("spec").obj("template").obj("spec").takeIf { it.size() > 0 }
                                                                       ?: item.obj("spec").obj("jobTemplate").obj("spec").obj("template").obj("spec")
    return spec.arr("containers").map { it.asJsonObject }
  }

  /** The ports of the containers of a pod or of a service. */
  fun ports(item: JsonObject): List<Int> = if (item.str("kind") == "Service") item.obj("spec").arr("ports").map { it.asJsonObject.int("port") }
  else item.obj("spec").arr("containers").flatMap { c -> c.asJsonObject.arr("ports").map { it.asJsonObject.int("containerPort") } }
}

/** The object field [name], or an empty object that is not part of this object. Reading never changes the JSON. */
internal fun JsonObject.obj(name: String): JsonObject = get(name) as? JsonObject ?: JsonObject()
internal fun JsonObject.arr(name: String): JsonArray = get(name) as? JsonArray ?: JsonArray()
internal fun JsonObject.str(name: String): String = (get(name) as? JsonPrimitive)?.asString.orEmpty()
internal fun JsonObject.int(name: String): Int = (get(name) as? JsonPrimitive)?.let { runCatching { it.asInt }.getOrNull() } ?: 0
internal fun JsonObject.bool(name: String): Boolean = (get(name) as? JsonPrimitive)?.let { runCatching { it.asBoolean }.getOrNull() } ?: false
internal fun JsonElement.objOrEmpty(): JsonObject = this as? JsonObject ?: JsonObject()
