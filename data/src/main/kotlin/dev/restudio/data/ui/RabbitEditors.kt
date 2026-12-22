package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.JBColor
import com.intellij.ui.JBIntSpinner
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.ColorIcon
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.grafana.MetricSeries
import dev.restudio.data.grafana.ui.MetricChart
import dev.restudio.data.rabbitmq.RabbitBinding
import dev.restudio.data.rabbitmq.RabbitManagement
import dev.restudio.data.rabbitmq.RabbitMessage
import dev.restudio.data.rabbitmq.RabbitSession
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.time.Duration
import java.time.Instant
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.Timer

/** A chart of the samples of the last ten minutes, with its title and a legend of the last values. */
internal class RabbitChart(title: String) : JPanel(BorderLayout(0, JBUI.scale(4))) {
  val chart = MetricChart()
  private val legend = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(10), 0)).apply { isOpaque = false }

  init {
    border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 1), JBUI.Borders.empty(6))
    getAccessibleContext().accessibleName = title
    add(JBLabel(title).apply { font = JBFont.label().asBold() }, BorderLayout.NORTH)
    add(chart, BorderLayout.CENTER)
    add(legend, BorderLayout.SOUTH)
    preferredSize = Dimension(JBUI.scale(420), JBUI.scale(220))
  }

  fun show(series: List<MetricSeries>) {
    val to = series.flatMap { it.points }.maxOfOrNull { it.time } ?: Instant.now()
    chart.show(series, to.minusSeconds(600), to, Duration.ofSeconds(10))
    legend.removeAll()
    series.forEachIndexed { index, item ->
      legend.add(JBLabel("${item.title}  ${item.last?.let(MetricChart::format) ?: "-"}", ColorIcon(JBUI.scale(9), MetricChart.color(index)), SwingConstants.LEFT))
    }
    legend.revalidate()
    legend.repaint()
  }
}

/**
 * The shared parts of the RabbitMQ views: the status line, the refresh action and the automatic refresh. The views
 * refresh every five seconds while they show, as the management UI does.
 */
abstract class RabbitEditor(project: Project, file: SourceFile) : SourceEditor(project, file) {
  protected val status = JBLabel().apply {
    border = JBUI.Borders.empty(4, 8)
    foreground = UIUtil.getContextHelpForeground()
  }
  private val auto = JBCheckBox(DataBundle.message("rabbit.auto.refresh"), true).apply {
    addActionListener { if (isSelected) timer.start() else timer.stop() }
  }
  private var loading = false
  private val timer = Timer(REFRESH_MILLIS) { if (!loading && content.isShowing) load() }
  protected val vhost: String? = file.node?.path?.get(RabbitSession.VHOST)

  /** Adds the toolbar with the refresh action, [actions] and [components] above [center]. */
  protected fun layout(place: String, center: JComponent, actions: List<com.intellij.openapi.actionSystem.AnAction> = emptyList(), components: List<JComponent> = emptyList()) {
    val bar = toolbar(place, listOf(action("data.editor.refresh", AllIcons.Actions.Refresh) { load() }.withShortcut(DataShortcut.REFRESH, content)) + actions, center)
    content.add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
      add(bar)
      components.forEach { add(it) }
      add(auto)
      add(status)
    }, BorderLayout.NORTH)
    content.add(center, BorderLayout.CENTER)
    timer.start()
  }

  /** Reads [block] in the background, and shows the result with [done]. An error goes to the status line. */
  protected fun <T> read(block: (RabbitSession) -> T, done: (T) -> Unit) {
    loading = true
    background({ session: DataSession -> block(session as? RabbitSession ?: error("Not a RabbitMQ connection")) },
               failed = { e ->
                 loading = false
                 status.text = (e.message ?: e.javaClass.simpleName).lineSequence().first().take(300)
               }) {
      loading = false
      done(it)
    }
  }

  abstract fun load()

  protected fun showBindings(view: ResultView, bindings: List<RabbitBinding>) =
    view.set(QueryResult.Table(listOf("source", "destination", "type", "routing key", "arguments").map { column(it) },
                               bindings.map { listOf(it.source, it.destination, it.destinationType, it.routingKey, it.arguments.takeIf { a -> a != "{}" }) }, false, 0))

  protected fun showFields(view: ResultView, fields: List<Pair<String, String>>) =
    view.set(QueryResult.Table(listOf(column("field"), column("value")), fields.map { listOf(it.first, it.second) }, false, 0))

  /** Opens the publish dialog and publishes the message through [exchange]. */
  protected fun publish(exchange: String, routingKey: String) {
    val vhost = vhost ?: return
    val dialog = RabbitPublishDialog(project, exchange.ifEmpty { RabbitSession.DEFAULT_EXCHANGE }, routingKey)
    if (!dialog.showAndGet() || !allowWrite()) return
    read({ it.management.publish(vhost, exchange, dialog.routingKey, dialog.payload, dialog.headers) }) { routed ->
      status.text = DataBundle.message(if (routed) "rabbit.published" else "rabbit.not.routed")
      load()
    }
  }

  override fun dispose() = timer.stop()

  companion object {
    private const val REFRESH_MILLIS = 5000

    fun column(key: String): String = DataBundle.message("rabbit.column.${key.replace(' ', '.').replace('/', '.')}")

    fun scroll(view: ResultView, name: String): JComponent {
      view.table.getAccessibleContext().accessibleName = name
      return JBScrollPane(view.table)
    }
  }
}

/** The overview of the broker: the queued messages, the message rates, the object counts, the alarms and the nodes. */
class RabbitOverviewEditor(project: Project, file: SourceFile) : RabbitEditor(project, file) {
  private val totals = JBLabel().apply { font = JBFont.label().biggerOn(2f) }
  private val objects = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
  private val alarms = JBLabel().apply { foreground = JBColor.RED }
  private val queued = RabbitChart(DataBundle.message("rabbit.chart.queued"))
  private val rates = RabbitChart(DataBundle.message("rabbit.chart.rates"))
  private val nodes = ResultView()

  init {
    val top = JPanel(VerticalLayout(JBUI.scale(6))).apply {
      border = JBUI.Borders.empty(6, 8)
      add(totals)
      add(objects)
      add(alarms)
      add(JPanel(GridLayout(1, 2, JBUI.scale(8), 0)).apply {
        add(queued)
        add(rates)
      })
      add(JBLabel(DataBundle.message("rabbit.overview.nodes")).apply { font = JBFont.label().asBold() })
    }
    val body = JPanel(BorderLayout()).apply {
      add(top, BorderLayout.NORTH)
      add(scroll(nodes, DataBundle.message("rabbit.overview.nodes")), BorderLayout.CENTER)
    }
    layout("ReStudioRabbitOverview", body)
    load()
  }

  override fun load() {
    status.text = DataBundle.message("grafana.running")
    read({ rabbit -> rabbit.management.overview() to rabbit.management.nodes() }) { (overview, nodeList) ->
      totals.text = DataBundle.message("rabbit.overview.totals", overview.ready, overview.unacked, overview.total,
                                       RabbitManagement.rate(overview.rates["publish"] ?: 0.0), RabbitManagement.rate(overview.rates["deliver_get"] ?: 0.0),
                                       RabbitManagement.rate(overview.rates["ack"] ?: 0.0))
      objects.text = overview.objects.entries.joinToString("   ") { (name, count) -> "${DataBundle.message("rabbit.object.$name")}: $count" }
      alarms.text = overview.alarms.joinToString("   ")
      alarms.isVisible = overview.alarms.isNotEmpty()
      queued.show(overview.lengths)
      rates.show(overview.rateSeries)
      nodes.set(QueryResult.Table(listOf("node", "running", "memory", "disk free", "file descriptors", "sockets", "processes", "uptime").map { column(it) },
                                  nodeList.map { node ->
                                    listOf(node.name, node.running.toString(), usage(node.memoryUsed, node.memoryLimit, node.memoryAlarm, bytes = true),
                                           "${size(node.diskFree)} / ${size(node.diskLimit)} limit" + if (node.diskAlarm) " ⚠" else "",
                                           "${node.fdUsed} / ${node.fdTotal}", "${node.socketsUsed} / ${node.socketsTotal}",
                                           "${node.processesUsed} / ${node.processesTotal}", uptime(node.uptimeMillis))
                                  }, false, 0))
      status.text = DataBundle.message("rabbit.overview.status", overview.version, overview.erlang, overview.cluster)
    }
  }

  override val loadedRows: Int get() = nodes.model.rowCount

  override fun getPreferredFocusedComponent(): JComponent = nodes.table

  companion object {
    private fun usage(used: Long, limit: Long, alarm: Boolean, bytes: Boolean): String =
      (if (bytes) "${size(used)} / ${size(limit)}" else "$used / $limit") + if (alarm) " ⚠" else ""

    fun size(bytes: Long): String = when {
      bytes >= 1L shl 30 -> String.format(java.util.Locale.ROOT, "%.1f GiB", bytes / (1L shl 30).toDouble())
      bytes >= 1L shl 20 -> String.format(java.util.Locale.ROOT, "%.1f MiB", bytes / (1L shl 20).toDouble())
      bytes >= 1L shl 10 -> String.format(java.util.Locale.ROOT, "%.1f KiB", bytes / (1L shl 10).toDouble())
      else -> "$bytes B"
    }

    fun uptime(millis: Long): String {
      val duration = Duration.ofMillis(millis)
      return when {
        duration.toDays() > 0 -> "${duration.toDays()}d ${duration.toHoursPart()}h"
        duration.toHours() > 0 -> "${duration.toHours()}h ${duration.toMinutesPart()}m"
        else -> "${duration.toMinutes()}m"
      }
    }
  }
}

/**
 * A list of the management UI: the queues or the exchanges of a virtual host, or the connections or the channels of
 * the broker. A double-click opens a queue or an exchange.
 */
class RabbitListEditor(project: Project, file: SourceFile) : RabbitEditor(project, file) {
  private val list = file.node!!.path.getValue(RabbitSession.FOLDER)
  private val view = ResultView()
  private val filter = JBTextField(18).apply {
    emptyText.text = DataBundle.message("rabbit.list.filter")
    getAccessibleContext().accessibleName = DataBundle.message("rabbit.list.filter")
    addActionListener { load() }
  }
  private var keys: List<Pair<String, String>> = emptyList()

  init {
    val filtered = list == RabbitSession.QUEUES || list == RabbitSession.EXCHANGES
    layout("ReStudioRabbitList", scroll(view, file.name), components = if (filtered) listOf(filter) else emptyList())
    view.table.addMouseListener(object : MouseAdapter() {
      override fun mouseClicked(e: MouseEvent) {
        if (e.clickCount == 2) open(view.table.rowAtPoint(e.point))
      }
    })
    load()
  }

  override fun load() {
    val text = filter.text.trim()
    read({ rabbit ->
      val management = rabbit.management
      when (list) {
        RabbitSession.QUEUES -> management.queues(vhost, text).let { queues ->
          Triple(listOf("name", "type", "features", "state", "ready", "unacked", "total", "incoming", "deliver/get", "ack", "consumers", "policy").map { column(it) },
                 queues.map { q ->
                   listOf(q.name, q.type, q.features.joinToString(" "), q.state, q.ready.toString(), q.unacked.toString(), q.total.toString(),
                          RabbitManagement.rate(q.incoming), RabbitManagement.rate(q.deliver), RabbitManagement.rate(q.ack), q.consumers.toString(), q.policy.orEmpty())
                 }, queues.map { it.vhost to it.name })
        }
        RabbitSession.EXCHANGES -> management.exchanges(vhost).filter { text.isEmpty() || it.name.contains(text, ignoreCase = true) }.let { exchanges ->
          Triple(listOf("name", "type", "features", "rate in", "rate out").map { column(it) },
                 exchanges.map { e -> listOf(e.name.ifEmpty { RabbitSession.DEFAULT_EXCHANGE }, e.type, e.features.joinToString(" "), RabbitManagement.rate(e.rateIn), RabbitManagement.rate(e.rateOut)) },
                 exchanges.map { it.vhost to it.name })
        }
        RabbitSession.CHANNELS -> management.channels().let { Triple(RabbitManagement.CHANNEL_COLUMNS.map(::title), it, emptyList()) }
        else -> management.connections().let { Triple(RabbitManagement.CONNECTION_COLUMNS.map(::title), it, emptyList()) }
      }
    }) { (columns, rows, opened) ->
      keys = opened
      view.set(QueryResult.Table(columns, rows, false, 0))
      status.text = DataBundle.message("rabbit.list.status", rows.size)
    }
  }

  private fun open(row: Int) {
    if (row < 0) return
    val (vhost, name) = keys.getOrNull(view.table.convertRowIndexToModel(row)) ?: return
    val queue = list == RabbitSession.QUEUES
    val title = name.ifEmpty { RabbitSession.DEFAULT_EXCHANGE }
    val node = DataNode(if (queue) NodeKind.COLLECTION else NodeKind.VIEW, title,
                        mapOf(RabbitSession.VHOST to vhost, (if (queue) RabbitSession.QUEUE else RabbitSession.EXCHANGE) to name), leaf = true)
    SourceFile.open(project, if (queue) SourceTab.RABBIT_QUEUE else SourceTab.RABBIT_EXCHANGE, file.connectionId, file.connectionName, node, title)
  }

  override val loadedRows: Int get() = view.model.rowCount

  override fun getPreferredFocusedComponent(): JComponent = view.table

  private fun title(column: String) = column.replaceFirstChar { it.uppercase() }
}

/**
 * One queue as the management UI shows it: its fields and charts, its consumers and bindings, and the "Get messages"
 * tab. The publish, purge and delete actions follow the write rules of the connection.
 */
class RabbitQueueEditor(project: Project, file: SourceFile) : RabbitEditor(project, file) {
  private val queue = file.node!!.path.getValue(RabbitSession.QUEUE)
  private val fields = ResultView()
  private val queued = RabbitChart(DataBundle.message("rabbit.chart.queued"))
  private val rates = RabbitChart(DataBundle.message("rabbit.chart.rates"))
  private val consumers = ResultView()
  private val bindings = ResultView()
  private val messages = ResultView()
  private val payload = TextView(project, this)
  private val count = JBIntSpinner(5, 1, RabbitSession.MAX_PEEK).apply {
    getAccessibleContext().accessibleName = DataBundle.message("rabbit.get.count")
  }
  private var got: List<RabbitMessage> = emptyList()
  private val tabs = JBTabbedPane()

  init {
    val overview = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
      border = JBUI.Borders.empty(6)
      add(JPanel(GridLayout(1, 2, JBUI.scale(8), 0)).apply {
        add(queued)
        add(rates)
      }, BorderLayout.NORTH)
      add(scroll(fields, DataBundle.message("rabbit.tab.overview")), BorderLayout.CENTER)
    }
    val get = JPanel(BorderLayout()).apply {
      add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
        add(JBLabel(DataBundle.message("rabbit.get.count")))
        add(count)
        add(JButton(DataBundle.message("rabbit.get.action")).apply { addActionListener { getMessages() } })
        add(JBLabel(DataBundle.message("rabbit.get.requeue")).apply { foreground = UIUtil.getContextHelpForeground() })
      }, BorderLayout.NORTH)
      add(JBSplitter(true, 0.45f).apply {
        firstComponent = scroll(messages, DataBundle.message("rabbit.tab.get"))
        secondComponent = payload
      }, BorderLayout.CENTER)
    }
    messages.table.selectionModel.addListSelectionListener { showPayload() }
    tabs.addTab(DataBundle.message("rabbit.tab.overview"), overview)
    tabs.addTab(DataBundle.message("rabbit.tab.consumers"), scroll(consumers, DataBundle.message("rabbit.tab.consumers")))
    tabs.addTab(DataBundle.message("rabbit.tab.bindings"), scroll(bindings, DataBundle.message("rabbit.tab.bindings")))
    tabs.addTab(DataBundle.message("rabbit.tab.get"), get)
    layout("ReStudioRabbitQueue", tabs, listOf(
      action("rabbit.publish.action", AllIcons.Actions.Upload) { publish("", queue) },
      action("rabbit.purge.action", AllIcons.Actions.GC) { purge() },
      action("rabbit.delete.action", AllIcons.General.Remove) { delete() },
    ))
    load()
  }

  override fun load() {
    val vhost = vhost ?: return
    read({ it.management.queue(vhost, queue) }) { detail ->
      showFields(fields, detail.fields)
      queued.show(detail.lengths)
      rates.show(detail.rateSeries)
      consumers.set(QueryResult.Table(listOf("consumer tag", "channel", "ack required", "prefetch", "active", "arguments").map { column(it) },
                                      detail.consumers.map { listOf(it.tag, it.channel, it.ackRequired.toString(), it.prefetch.toString(), it.active.toString(), it.arguments.takeIf { a -> a != "{}" }) },
                                      false, 0))
      showBindings(bindings, detail.bindings)
      tabs.setTitleAt(1, DataBundle.message("rabbit.tab.consumers") + " (${detail.consumers.size})")
      tabs.setTitleAt(2, DataBundle.message("rabbit.tab.bindings") + " (${detail.bindings.size})")
      status.text = DataBundle.message("rabbit.queue.status", detail.row.total, detail.row.ready, detail.row.unacked, detail.row.consumers)
    }
  }

  private fun getMessages() {
    val vhost = vhost ?: return
    val number = count.number
    read({ it.peek(vhost, queue, number) }) { list ->
      got = list
      messages.set(QueryResult.Table(listOf("exchange", "routing key", "redelivered", "payload", "properties").map { column(it) },
                                     list.map { listOf(it.exchange, it.routingKey, it.redelivered.toString(), it.payload.take(PAYLOAD_CELL), it.properties) }, false, 0))
      if (list.isNotEmpty()) messages.table.setRowSelectionInterval(0, 0)
      status.text = DataBundle.message("rabbit.get.status", list.size)
    }
  }

  private fun showPayload() {
    val row = messages.table.selectedRow.takeIf { it >= 0 } ?: return
    val message = got.getOrNull(messages.table.convertRowIndexToModel(row)) ?: return
    val json = runCatching { com.google.gson.JsonParser.parseString(message.payload) }.getOrNull()?.takeIf { it.isJsonObject || it.isJsonArray }
    if (json != null) payload.show(com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(json), "json")
    else payload.show(message.payload, "txt")
  }

  private fun purge() {
    val vhost = vhost ?: return
    if (Messages.showYesNoDialog(project, DataBundle.message("rabbit.purge.confirm", queue), DataBundle.message("rabbit.purge.action"), Messages.getWarningIcon()) != Messages.YES) return
    if (!allowWrite(confirmed = true)) return
    read({ it.management.purge(vhost, queue) }) {
      status.text = DataBundle.message("rabbit.purged", queue)
      load()
    }
  }

  private fun delete() {
    val vhost = vhost ?: return
    if (Messages.showYesNoDialog(project, DataBundle.message("rabbit.delete.confirm", queue), DataBundle.message("rabbit.delete.action"), Messages.getWarningIcon()) != Messages.YES) return
    if (!allowWrite(confirmed = true)) return
    read({ it.management.deleteQueue(vhost, queue) }) { FileEditorManager.getInstance(project).closeFile(file) }
  }

  override val loadedRows: Int get() = fields.model.rowCount

  override fun getPreferredFocusedComponent(): JComponent = tabs

  companion object {
    private const val PAYLOAD_CELL = 500
  }
}

/** One exchange: its fields and rates, the bindings from it and to it, and the publish action. */
class RabbitExchangeEditor(project: Project, file: SourceFile) : RabbitEditor(project, file) {
  private val exchange = file.node!!.path.getValue(RabbitSession.EXCHANGE)
  private val fields = ResultView()
  private val rates = RabbitChart(DataBundle.message("rabbit.chart.rates"))
  private val from = ResultView()
  private val to = ResultView()
  private val tabs = JBTabbedPane()

  init {
    tabs.addTab(DataBundle.message("rabbit.tab.overview"), JPanel(BorderLayout(0, JBUI.scale(6))).apply {
      border = JBUI.Borders.empty(6)
      add(rates, BorderLayout.NORTH)
      add(scroll(fields, DataBundle.message("rabbit.tab.overview")), BorderLayout.CENTER)
    })
    tabs.addTab(DataBundle.message("rabbit.tab.bindings.from"), scroll(from, DataBundle.message("rabbit.tab.bindings.from")))
    tabs.addTab(DataBundle.message("rabbit.tab.bindings.to"), scroll(to, DataBundle.message("rabbit.tab.bindings.to")))
    layout("ReStudioRabbitExchange", tabs, listOf(action("rabbit.publish.action", AllIcons.Actions.Upload) { publish(exchange, "") }))
    load()
  }

  override fun load() {
    val vhost = vhost ?: return
    read({ it.management.exchange(vhost, exchange) }) { detail ->
      showFields(fields, detail.fields)
      rates.show(detail.rateSeries)
      showBindings(from, detail.from)
      showBindings(to, detail.to)
      tabs.setTitleAt(1, DataBundle.message("rabbit.tab.bindings.from") + " (${detail.from.size})")
      tabs.setTitleAt(2, DataBundle.message("rabbit.tab.bindings.to") + " (${detail.to.size})")
      status.text = detail.row.type
    }
  }

  override val loadedRows: Int get() = fields.model.rowCount

  override fun getPreferredFocusedComponent(): JComponent = tabs
}

/** The "Publish message" form of the management UI: the routing key, the headers and the payload. */
class RabbitPublishDialog(project: Project, exchange: String, routingKey: String) : DialogWrapper(project) {
  private val key = JBTextField(routingKey, 30).apply { getAccessibleContext().accessibleName = DataBundle.message("rabbit.publish.key") }
  private val headerArea = JBTextArea(3, 40).apply {
    emptyText.text = DataBundle.message("rabbit.publish.headers.hint")
    getAccessibleContext().accessibleName = DataBundle.message("rabbit.publish.headers")
  }
  private val payloadArea = JBTextArea(10, 40).apply { getAccessibleContext().accessibleName = DataBundle.message("rabbit.publish.payload") }

  init {
    title = DataBundle.message("rabbit.publish.title", exchange)
    init()
  }

  val routingKey: String get() = key.text.trim()
  val payload: String get() = payloadArea.text
  val headers: Map<String, String>
    get() = headerArea.text.lines().map { it.trim() }.filter { it.isNotEmpty() }.associate { it.substringBefore('=').trim() to it.substringAfter('=', "").trim() }

  override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
    .addLabeledComponent(DataBundle.message("rabbit.publish.key"), key)
    .addLabeledComponent(DataBundle.message("rabbit.publish.headers"), JBScrollPane(headerArea), true)
    .addLabeledComponent(DataBundle.message("rabbit.publish.payload"), JBScrollPane(payloadArea), true)
    .panel

  override fun getPreferredFocusedComponent(): JComponent = payloadArea
}
