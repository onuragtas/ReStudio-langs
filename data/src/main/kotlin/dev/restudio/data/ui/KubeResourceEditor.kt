package dev.restudio.data.ui

import com.google.gson.JsonObject
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.ui.ConsoleView
import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.api.QueryResult
import dev.restudio.data.k8s.Kube
import dev.restudio.data.k8s.KubeKind
import dev.restudio.data.k8s.KubePortForwards
import dev.restudio.data.k8s.Kubectl
import dev.restudio.data.k8s.KubernetesSession
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * One Kubernetes resource in tabs: an overview of its state, its YAML, the `kubectl describe` text, its events and,
 * for a pod or a workload, its logs. The toolbar opens a terminal in a pod, starts a port forward, restarts or scales a
 * workload and deletes a pod. A change asks as the write rules of the connection say.
 */
class KubeResourceEditor(project: Project, file: SourceFile) : SourceEditor(project, file) {
  private val kind = KubeKind.valueOf(file.node!!.path.getValue(KubernetesSession.KIND))
  private val namespace = file.node!!.path[KubernetesSession.NS]
  private val name = file.node!!.path.getValue(KubernetesSession.NAME)
  private val status = JBLabel().apply {
    border = JBUI.Borders.empty(4, 8)
    foreground = UIUtil.getContextHelpForeground()
  }
  private val overview = ResultView()
  private val yaml = TextView(project, this)
  private val describe = TextView(project, this)
  private val events = ResultView()
  private var item: JsonObject? = null
  private var kubectl: Kubectl? = null
  private var showSecrets = false
  private val tabs = JBTabbedPane()
  private val logs: LogsPanel? = if (kind.hasLogs) LogsPanel() else null

  init {
    overview.table.getAccessibleContext().accessibleName = DataBundle.message("k8s.tab.overview")
    events.table.getAccessibleContext().accessibleName = DataBundle.message("k8s.tab.events")
    tabs.addTab(DataBundle.message("k8s.tab.overview"), JBScrollPane(overview.table))
    tabs.addTab(DataBundle.message("k8s.tab.yaml"), yaml)
    tabs.addTab(DataBundle.message("k8s.tab.describe"), describe)
    tabs.addTab(DataBundle.message("k8s.tab.events"), JBScrollPane(events.table))
    logs?.let { tabs.addTab(DataBundle.message("k8s.tab.logs"), it) }
    val actions = buildList {
      add(action("data.editor.refresh", AllIcons.Actions.Refresh) { load() }.withShortcut(DataShortcut.REFRESH, content))
      if (kind == KubeKind.POD) add(action("k8s.action.terminal", AllIcons.Debugger.Console) { terminal() })
      if (kind in setOf(KubeKind.POD, KubeKind.SERVICE, KubeKind.DEPLOYMENT, KubeKind.STATEFULSET)) add(action("k8s.action.forward", AllIcons.Actions.Forward) { forward() })
      if (kind in setOf(KubeKind.DEPLOYMENT, KubeKind.STATEFULSET, KubeKind.DAEMONSET)) add(action("k8s.action.restart", AllIcons.Actions.Restart) { restart() })
      if (kind in setOf(KubeKind.DEPLOYMENT, KubeKind.STATEFULSET, KubeKind.REPLICASET)) add(action("k8s.action.scale", AllIcons.Actions.ShowAsTree) { scale() })
      if (kind == KubeKind.SECRET) add(action("k8s.action.secrets", AllIcons.Actions.Show) { toggleSecrets() })
      if (kind == KubeKind.POD) add(action("k8s.action.delete", AllIcons.General.Remove) { delete() })
    }
    content.add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
      add(toolbar("ReStudioKubeResource", actions, tabs))
      add(status)
    }, BorderLayout.NORTH)
    content.add(tabs, BorderLayout.CENTER)
    load()
  }

  fun load() {
    status.text = DataBundle.message("grafana.running")
    background({ session ->
      val kube = session as? KubernetesSession ?: error("Not a Kubernetes connection")
      val json = kube.item(kind, namespace, name)
      val text = runCatching { kube.describe(kind, namespace, name) }.getOrElse { it.message.orEmpty() }
      val list = runCatching { kube.events(namespace, kind, name) }.getOrDefault(emptyList())
      Snapshot(kube.kubectl, json, text, list)
    }, failed = { e -> status.text = (e.message ?: e.javaClass.simpleName).lineSequence().first().take(300) }) { show(it) }
  }

  private class Snapshot(val kubectl: Kubectl, val item: JsonObject, val describe: String, val events: List<JsonObject>)

  private fun show(snapshot: Snapshot) {
    item = snapshot.item
    kubectl = snapshot.kubectl
    overview.set(QueryResult.Table(listOf(DataBundle.message("k8s.column.field"), DataBundle.message("k8s.column.value")),
                                   KubeOverview.rows(snapshot.item).map { listOf(it.first, it.second) }, false, 0))
    yaml.show(KubernetesSession.yaml(snapshot.item, showSecrets), "yaml")
    describe.show(snapshot.describe, "txt")
    events.set(QueryResult.Table(KubeKind.EVENT.columns, snapshot.events.map { KubeKind.EVENT.row(it) }, false, 0))
    tabs.setTitleAt(3, DataBundle.message("k8s.tab.events") + " (${snapshot.events.size})")
    logs?.containers(Kube.containers(snapshot.item))
    status.text = runCatching { kind.summary(snapshot.item) }.getOrNull().orEmpty()
  }

  /** The target of `kubectl logs` and `port-forward`: the pod name, or kind/name for a workload. */
  private val target: String get() = if (kind == KubeKind.POD) name else "${kind.resource.removeSuffix("s")}/$name"

  private fun terminal() {
    val client = kubectl ?: return
    if (!allowWrite()) return
    val container = Kube.containers(item ?: return).let { if (it.size > 1) choose(it) ?: return else it.firstOrNull() }
    KubePortForwards.openTerminal(project, client, namespace, name, container)
  }

  private fun forward() {
    val client = kubectl ?: return
    val ports = item?.let { Kube.ports(it.takeIf { kind == KubeKind.POD || kind == KubeKind.SERVICE } ?: it.getAsJsonObject("spec").getAsJsonObject("template")) }.orEmpty()
    val text = Messages.showInputDialog(project, DataBundle.message("k8s.forward.prompt"), DataBundle.message("k8s.forward.title"), null,
                                        ports.firstOrNull()?.let { "0:$it" } ?: "0:80", null) ?: return
    val (local, remote) = text.split(':').map { it.trim().toIntOrNull() }.let { (it.getOrNull(0) ?: 0) to it.getOrNull(1) }
    if (remote == null) return
    status.text = DataBundle.message("k8s.forward.starting")
    background({ KubePortForwards.getInstance(project).start(client, file.connectionId, namespace, target, local, remote) }) { forward ->
      status.text = DataBundle.message("k8s.forward.started", forward.local, forward.remote)
      if (Messages.showYesNoDialog(project, DataBundle.message("k8s.forward.open", forward.local), DataBundle.message("k8s.forward.title"), null) == Messages.YES) {
        BrowserUtil.browse("http://127.0.0.1:${forward.local}/")
      }
    }
  }

  private fun restart() {
    if (!allowWrite(confirmed = Messages.showYesNoDialog(project, DataBundle.message("k8s.restart.confirm", name), DataBundle.message("k8s.action.restart"), null) == Messages.YES)) return
    change(listOf("rollout", "restart", target))
  }

  private fun scale() {
    val current = item?.getAsJsonObject("spec")?.get("replicas")?.asInt ?: 1
    val text = Messages.showInputDialog(project, DataBundle.message("k8s.scale.prompt", name), DataBundle.message("k8s.action.scale"), null, current.toString(), null) ?: return
    val replicas = text.trim().toIntOrNull()?.takeIf { it >= 0 } ?: return
    if (!allowWrite(confirmed = true)) return
    change(listOf("scale", target, "--replicas=$replicas"))
  }

  private fun delete() {
    if (!allowWrite(confirmed = Messages.showYesNoDialog(project, DataBundle.message("k8s.delete.confirm", name), DataBundle.message("k8s.action.delete"), null) == Messages.YES)) return
    change(listOf("delete", "pod", name, "--wait=false"))
  }

  private fun toggleSecrets() {
    if (!showSecrets && Messages.showYesNoDialog(project, DataBundle.message("k8s.secrets.confirm"), DataBundle.message("k8s.action.secrets"), null) != Messages.YES) return
    showSecrets = !showSecrets
    item?.let { yaml.show(KubernetesSession.yaml(it, showSecrets), "yaml") }
  }

  private fun change(args: List<String>) {
    val client = kubectl ?: return
    status.text = DataBundle.message("grafana.running")
    background({ client.run(args + (namespace?.let { listOf("-n", it) } ?: emptyList())) }) { output ->
      status.text = output.trim().lineSequence().firstOrNull().orEmpty()
      load()
    }
  }

  private fun choose(containers: List<String>): String? =
    Messages.showEditableChooseDialog(DataBundle.message("k8s.container.choose"), DataBundle.message("k8s.action.terminal"), null,
                                      containers.toTypedArray(), containers.first(), null)?.takeIf { it in containers }

  override val loadedRows: Int get() = overview.model.rowCount

  override fun getPreferredFocusedComponent(): JComponent = tabs

  /** The logs of the pod or the workload in a console: the container, the last lines, follow and the previous container. */
  private inner class LogsPanel : JPanel(BorderLayout()) {
    private val console: ConsoleView = TextConsoleBuilderFactory.getInstance().createBuilder(project).console.also { Disposer.register(this@KubeResourceEditor, it) }
    private val container = ComboBox<String>().apply { getAccessibleContext().accessibleName = DataBundle.message("k8s.logs.container") }
    private val tail = ComboBox(DefaultComboBoxModel(arrayOf(100, 500, 1000, 5000))).apply {
      selectedItem = 500
      renderer = textRenderer { lines: Int -> DataBundle.message("k8s.logs.tail", lines) }
    }
    private val follow = JBCheckBox(DataBundle.message("k8s.logs.follow"), true)
    private val previous = JBCheckBox(DataBundle.message("k8s.logs.previous"))
    private var handler: OSProcessHandler? = null

    init {
      add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
        add(container)
        add(tail)
        add(follow)
        add(previous)
        add(com.intellij.ui.components.ActionLink(DataBundle.message("k8s.logs.show")) { start() })
      }, BorderLayout.NORTH)
      add(console.component, BorderLayout.CENTER)
      Disposer.register(this@KubeResourceEditor) { handler?.destroyProcess() }
    }

    fun containers(names: List<String>) {
      val before = container.selectedItem
      container.model = DefaultComboBoxModel(names.toTypedArray())
      container.isVisible = names.size > 1
      if (before in names) container.selectedItem = before
      if (handler == null) start()
    }

    fun start() {
      val client = kubectl ?: return
      handler?.destroyProcess()
      console.clear()
      val args = listOf("logs", target, "--tail", tail.item.toString(), "--timestamps") + (namespace?.let { listOf("-n", it) } ?: emptyList()) +
                 ((container.selectedItem as? String)?.let { listOf("-c", it) } ?: emptyList()) +
                 (if (follow.isSelected) listOf("-f") else emptyList()) + (if (previous.isSelected) listOf("--previous") else emptyList())
      val process = OSProcessHandler(GeneralCommandLine(client.command(args)).withCharset(Charsets.UTF_8))
      console.attachToProcess(process)
      process.startNotify()
      handler = process
    }
  }
}

/** The overview rows of a resource: the common metadata, then the fields of its kind. */
object KubeOverview {
  fun rows(item: JsonObject): List<Pair<String, String>> {
    val rows = mutableListOf<Pair<String, String>>()
    val meta = item.getAsJsonObject("metadata") ?: JsonObject()
    fun text(obj: JsonObject?, name: String) = obj?.get(name)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
    fun map(obj: JsonObject?) = obj?.entrySet()?.joinToString(", ") { (key, value) -> "$key=${if (value.isJsonPrimitive) value.asString else value}" }.orEmpty()
    rows += "Kind" to text(item, "kind")
    rows += "Name" to text(meta, "name")
    text(meta, "namespace").takeIf { it.isNotEmpty() }?.let { rows += "Namespace" to it }
    rows += "Created" to "${text(meta, "creationTimestamp")} (${Kube.age(text(meta, "creationTimestamp"))})"
    map(meta.getAsJsonObject("labels")).takeIf { it.isNotEmpty() }?.let { rows += "Labels" to it }
    meta.getAsJsonArray("ownerReferences")?.joinToString(", ") { "${text(it.asJsonObject, "kind")}/${text(it.asJsonObject, "name")}" }?.let { rows += "Owner" to it }
    val spec = item.getAsJsonObject("spec")
    val status = item.getAsJsonObject("status")
    when (text(item, "kind")) {
      "Pod" -> {
        rows += "Status" to Kube.podStatus(item)
        rows += "Node" to text(spec, "nodeName")
        rows += "Pod IP" to text(status, "podIP")
        rows += "QoS" to text(status, "qosClass")
        status?.getAsJsonArray("containerStatuses")?.forEach { element ->
          val container = element.asJsonObject
          val state = container.getAsJsonObject("state")?.entrySet()?.firstOrNull()?.let { (key, value) ->
            key + (text(value.asJsonObject, "reason").takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: "")
          }.orEmpty()
          rows += "Container ${text(container, "name")}" to "${text(container, "image")} · ready=${text(container, "ready")} · restarts=${text(container, "restartCount")} · $state"
          container.getAsJsonObject("lastState")?.getAsJsonObject("terminated")?.let { last ->
            rows += "  last termination" to "${text(last, "reason")} exit=${text(last, "exitCode")} at ${text(last, "finishedAt")}"
          }
        }
      }
      "Deployment", "StatefulSet", "ReplicaSet" -> {
        rows += "Replicas" to "${text(status, "readyReplicas").ifEmpty { "0" }} ready / ${text(spec, "replicas")} desired · ${text(status, "updatedReplicas").ifEmpty { "0" }} updated · ${text(status, "availableReplicas").ifEmpty { "0" }} available"
        spec?.getAsJsonObject("strategy")?.let { rows += "Strategy" to text(it, "type") }
        rows += "Selector" to map(spec?.getAsJsonObject("selector")?.getAsJsonObject("matchLabels"))
        spec?.getAsJsonObject("template")?.getAsJsonObject("spec")?.getAsJsonArray("containers")?.forEach { c ->
          rows += "Container ${text(c.asJsonObject, "name")}" to text(c.asJsonObject, "image")
        }
      }
      "Service" -> {
        rows += "Type" to text(spec, "type")
        rows += "Cluster IP" to text(spec, "clusterIP")
        rows += "Ports" to spec?.getAsJsonArray("ports")?.joinToString(", ") { p -> p.asJsonObject.let { "${text(it, "name")} ${text(it, "port")}→${text(it, "targetPort")}/${text(it, "protocol")}".trim() } }.orEmpty()
        rows += "Selector" to map(spec?.getAsJsonObject("selector"))
      }
      "ConfigMap" -> item.getAsJsonObject("data")?.keySet()?.let { rows += "Keys" to it.joinToString(", ") }
      "Secret" -> {
        rows += "Type" to text(item, "type")
        item.getAsJsonObject("data")?.keySet()?.let { rows += "Keys" to it.joinToString(", ") }
      }
      "Node" -> {
        val info = status?.getAsJsonObject("nodeInfo")
        rows += "Kubelet" to text(info, "kubeletVersion")
        rows += "OS" to "${text(info, "osImage")} · ${text(info, "architecture")} · ${text(info, "containerRuntimeVersion")}"
        rows += "Capacity" to map(status?.getAsJsonObject("capacity"))
        rows += "Allocatable" to map(status?.getAsJsonObject("allocatable"))
      }
      "Job" -> rows += "Status" to "succeeded=${text(status, "succeeded").ifEmpty { "0" }} failed=${text(status, "failed").ifEmpty { "0" }} active=${text(status, "active").ifEmpty { "0" }}"
      "CronJob" -> {
        rows += "Schedule" to text(spec, "schedule")
        rows += "Last schedule" to text(status, "lastScheduleTime")
      }
    }
    status?.getAsJsonArray("conditions")?.forEach { element ->
      val condition = element.asJsonObject
      rows += "Condition ${text(condition, "type")}" to "${text(condition, "status")} ${text(condition, "reason")} ${text(condition, "message")}".trim()
    }
    return rows
  }
}
