package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.api.QueryResult
import dev.restudio.data.k8s.Kube
import dev.restudio.data.k8s.KubePortForwards
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.time.Duration
import java.time.Instant
import javax.swing.JComponent
import javax.swing.JPanel

/** The port forwards that the IDE started for a Kubernetes connection, with the actions to open and to stop one. */
class KubeForwardsEditor(project: Project, file: SourceFile) : SourceEditor(project, file) {
  private val view = ResultView()
  private val status = JBLabel().apply {
    border = JBUI.Borders.empty(4, 8)
    foreground = UIUtil.getContextHelpForeground()
  }
  private var shown: List<KubePortForwards.Forward> = emptyList()

  init {
    view.table.getAccessibleContext().accessibleName = DataBundle.message("k8s.node.forwards")
    val bar = toolbar("ReStudioKubeForwards", listOf(
      action("data.editor.refresh", AllIcons.Actions.Refresh) { load() },
      action("k8s.forward.browse", AllIcons.General.Web, { selected() != null }) { selected()?.let { BrowserUtil.browse("http://127.0.0.1:${it.local}/") } },
      action("k8s.forward.stop", AllIcons.Actions.Suspend, { selected() != null }) {
        selected()?.let { KubePortForwards.getInstance(project).stop(it) }
        load()
      },
    ), view.table)
    content.add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
      add(bar)
      add(status)
    }, BorderLayout.NORTH)
    content.add(JBScrollPane(view.table), BorderLayout.CENTER)
    load()
  }

  private fun selected(): KubePortForwards.Forward? = view.table.selectedRow.takeIf { it >= 0 }?.let { shown.getOrNull(view.table.convertRowIndexToModel(it)) }

  fun load() {
    shown = KubePortForwards.getInstance(project).of(file.connectionId)
    fun column(key: String) = DataBundle.message("k8s.forward.column.$key")
    view.set(QueryResult.Table(listOf("target", "namespace", "local", "remote", "since", "state").map(::column), shown.map { forward ->
      listOf(forward.target, forward.namespace.orEmpty(), "127.0.0.1:${forward.local}", forward.remote.toString(),
             Kube.duration(Duration.between(forward.started, Instant.now())),
             DataBundle.message(if (forward.alive) "k8s.forward.alive" else "k8s.forward.stopped"))
    }, false, 0))
    view.table.emptyText.text = DataBundle.message("k8s.forward.empty")
    status.text = DataBundle.message("k8s.forward.status", shown.count { it.alive })
  }

  override val loadedRows: Int get() = 1

  override fun getPreferredFocusedComponent(): JComponent = view.table
}
