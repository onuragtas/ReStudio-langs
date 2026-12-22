package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.k8s.KubeKind
import dev.restudio.data.k8s.KubernetesSession
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The resources of one kind in a namespace, as `kubectl get` lists them, with the CPU and memory of the pods and the
 * nodes when the cluster has a metrics server. A label selector filters the list. A double-click opens a resource.
 */
class KubeListEditor(project: Project, file: SourceFile) : SourceEditor(project, file) {
  private val kind = KubeKind.valueOf(file.node!!.path.getValue(KubernetesSession.KIND))
  private val namespace = file.node!!.path[KubernetesSession.NS]
  private val status = JBLabel().apply {
    border = JBUI.Borders.empty(4, 8)
    foreground = UIUtil.getContextHelpForeground()
  }
  private val selector = JBTextField(18).apply {
    emptyText.text = DataBundle.message("k8s.list.selector")
    getAccessibleContext().accessibleName = DataBundle.message("k8s.list.selector.name")
    addActionListener { load() }
  }
  private val warnings = JBCheckBox(DataBundle.message("k8s.events.warnings")).apply { addActionListener { load() } }
  private val view = ResultView()
  private var names: List<String> = emptyList()

  init {
    view.table.getAccessibleContext().accessibleName = DataBundle.message("k8s.list.name", kind.title)
    val bar = toolbar("ReStudioKubeList", listOf(
      action("data.editor.refresh", AllIcons.Actions.Refresh) { load() }.withShortcut(DataShortcut.REFRESH, content),
    ), view.table)
    content.add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
      add(bar)
      if (kind == KubeKind.EVENT) add(warnings) else add(selector)
      add(status)
    }, BorderLayout.NORTH)
    content.add(JBScrollPane(view.table), BorderLayout.CENTER)
    view.table.addMouseListener(object : MouseAdapter() {
      override fun mouseClicked(e: MouseEvent) {
        if (e.clickCount == 2) open(view.table.rowAtPoint(e.point))
      }
    })
    load()
  }

  fun load() {
    status.text = DataBundle.message("grafana.running")
    val labels = selector.text.trim()
    val onlyWarnings = warnings.isSelected
    background({ session ->
      val kube = session as? KubernetesSession ?: error("Not a Kubernetes connection")
      if (kind == KubeKind.EVENT) {
        val events = kube.events(namespace, warningsOnly = onlyWarnings)
        Triple(kind.columns, events.map { kind.row(it) }, events.map { "" })
      }
      else {
        val items = kube.kubectl.items(kind.resource, if (kind.namespaced) namespace else null, labels.ifEmpty { null }).sortedBy { it.getAsJsonObject("metadata").get("name").asString }
        val top = if (kind == KubeKind.POD || kind == KubeKind.NODE) kube.top(kind, namespace) else null
        val columns = kind.columns + if (top != null) listOf("CPU", "MEMORY") else emptyList()
        val rows = items.map { item ->
          val row = kind.row(item)
          row + if (top != null) top[row[0]]?.let { listOf(it.first, it.second) } ?: listOf("", "") else emptyList()
        }
        Triple(columns, rows, items.map { it.getAsJsonObject("metadata").get("name").asString })
      }
    }, failed = { e -> status.text = (e.message ?: e.javaClass.simpleName).lineSequence().first().take(300) }) { (columns, rows, keys) ->
      names = keys
      view.set(QueryResult.Table(columns, rows, false, 0))
      status.text = DataBundle.message("k8s.list.status", rows.size)
    }
  }

  private fun open(row: Int) {
    if (row < 0 || kind == KubeKind.EVENT) return
    val name = names.getOrNull(view.table.convertRowIndexToModel(row)) ?: return
    val path = buildMap {
      namespace?.let { put(KubernetesSession.NS, it) }
      put(KubernetesSession.KIND, kind.name)
      put(KubernetesSession.NAME, name)
    }
    SourceFile.open(project, SourceTab.K8S_RESOURCE, file.connectionId, file.connectionName, DataNode(NodeKind.VIEW, name, path, leaf = true), name)
  }

  override val loadedRows: Int get() = view.model.rowCount

  override fun getPreferredFocusedComponent(): JComponent = view.table
}
