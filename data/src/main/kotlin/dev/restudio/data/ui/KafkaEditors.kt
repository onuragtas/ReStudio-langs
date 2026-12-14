package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.kafka.KafkaBrowse
import dev.restudio.data.kafka.KafkaData
import dev.restudio.data.kafka.KafkaMessage
import dev.restudio.data.kafka.KafkaStart
import dev.restudio.data.kafka.OffsetChange
import dev.restudio.data.kafka.ResetTarget
import dev.restudio.data.value.ValueViewer
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.time.Instant
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel

/** The node path keys of the Kafka tree. */
internal const val KAFKA_TOPIC = "topic"
internal const val KAFKA_GROUP = "group"

/**
 * The message browser of one topic: read from the latest messages, from the beginning, from an offset or from a time,
 * in all partitions or in one. The value panel shows the selected message. Produce sends a new message.
 */
class KafkaTopicEditor(project: Project, file: SourceFile) : SourceEditor(project, file) {
  private val topic = file.node!!.path.getValue(KAFKA_TOPIC)
  private val messages = ResultView()
  private val start = ComboBox(DefaultComboBoxModel(KafkaStart.entries.toTypedArray())).apply {
    renderer = textRenderer { DataBundle.message("kafka.start." + it.name.lowercase()) }
  }
  private val partition = ComboBox(DefaultComboBoxModel(arrayOf<Int?>(null))).apply {
    renderer = textRenderer(DataBundle.message("kafka.partition.all")) { it.toString() }
  }
  private val offset = JBTextField(8)
  private val timestamp = JBTextField(Instant.now().minusSeconds(3600).toString(), 18)
  private val limit = JSpinner(SpinnerNumberModel(100, 1, 500, 50))
  private val status = JBLabel().apply { border = JBUI.Borders.empty(2, 8) }
  private val viewer = ValueViewer(project, this)

  init {
    val bar = toolbar("ReStudioKafkaTopic", listOf(
      action("kafka.browse.read", AllIcons.Actions.Refresh) { read() }.withShortcut(DataShortcut.REFRESH, content),
      action("kafka.produce.action", AllIcons.Actions.Upload) { produce() },
    ), messages.table)
    val options = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
      add(bar)
      add(JBLabel(DataBundle.message("kafka.browse.start")))
      add(start)
      add(JBLabel(DataBundle.message("kafka.browse.offset")))
      add(offset)
      add(JBLabel(DataBundle.message("kafka.browse.time")))
      add(timestamp)
      add(JBLabel(DataBundle.message("kafka.browse.partition")))
      add(partition)
      add(JBLabel(DataBundle.message("kafka.browse.limit")))
      add(limit)
    }
    start.addActionListener { updateFields() }
    updateFields()
    val splitter = JBSplitter(false, 0.65f).apply {
      firstComponent = JBScrollPane(messages.table)
      secondComponent = viewer
    }
    messages.table.selectionModel.addListSelectionListener {
      if (!it.valueIsAdjusting) viewer.show(messages.selected(VALUE_COLUMN)?.toByteArray(), false)
    }
    content.add(options, BorderLayout.NORTH)
    content.add(splitter, BorderLayout.CENTER)
    content.add(status, BorderLayout.SOUTH)
    background({ KafkaData(it).partitions(topic) }) { list ->
      partition.model = DefaultComboBoxModel((listOf<Int?>(null) + list).toTypedArray())
    }
    read()
  }

  private fun updateFields() {
    offset.isEnabled = start.item == KafkaStart.OFFSET
    timestamp.isEnabled = start.item == KafkaStart.TIMESTAMP
  }

  private fun read() {
    val browse = try {
      KafkaBrowse(topic, start.item ?: KafkaStart.LATEST, limit.value as Int, partition.item, offset.text.trim().toLongOrNull()
        ?.takeIf { start.item == KafkaStart.OFFSET }, timestamp.text.takeIf { start.item == KafkaStart.TIMESTAMP }).also { it.command() }
    }
    catch (e: IllegalArgumentException) {
      return showError(e)
    }
    status.text = DataBundle.message("data.editor.loading")
    background({ KafkaData(it).browse(browse) }, failed = { e -> status.text = ""; showError(e) }) { table ->
      messages.set(table)
      status.text = DataBundle.message("kafka.browse.status", table.rows.size, table.millis)
    }
  }

  private fun produce() {
    background({ KafkaData(it).partitions(topic) }) { partitions ->
      val dialog = KafkaProduceDialog(project, topic, partitions)
      if (!dialog.showAndGet() || !allowWrite()) return@background
      val message = dialog.message()
      background({ KafkaData(it).produce(message) }) { (p, o) ->
        status.text = DataBundle.message("kafka.sent", p, o)
      }
    }
  }

  override val loadedRows: Int get() = messages.model.rowCount

  override fun getPreferredFocusedComponent(): JComponent = messages.table

  companion object {
    private const val VALUE_COLUMN = 4
  }
}

/** The produce dialog: the key, the partition, the headers and the value of one message. */
class KafkaProduceDialog(project: Project, topic: String, partitions: List<Int>) : DialogWrapper(project) {
  private val key = JBTextField(30)
  private val partition = ComboBox(DefaultComboBoxModel((listOf<Int?>(null) + partitions).toTypedArray())).apply {
    renderer = textRenderer(DataBundle.message("kafka.produce.partition.auto")) { it.toString() }
  }
  private val headers = JBTextArea(3, 30).apply { emptyText.text = DataBundle.message("kafka.produce.headers.hint") }
  private val value = jsonField(project, "", 10)
  private val topicName = topic

  init {
    title = DataBundle.message("kafka.produce.title", topic)
    init()
  }

  override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
    .addLabeledComponent(DataBundle.message("kafka.produce.key"), key)
    .addLabeledComponent(DataBundle.message("kafka.produce.partition"), partition)
    .addLabeledComponent(DataBundle.message("kafka.produce.headers"), JBScrollPane(headers), true)
    .addLabeledComponent(DataBundle.message("kafka.produce.value"), value, true)
    .panel

  override fun getPreferredFocusedComponent(): JComponent = value

  override fun doValidate(): ValidationInfo? =
    runCatching { KafkaMessage.parseHeaders(headers.text) }.exceptionOrNull()?.let { ValidationInfo(it.message.orEmpty(), headers) }

  fun message() = KafkaMessage(topicName, value.text, key.text.ifEmpty { null }, KafkaMessage.parseHeaders(headers.text), partition.item)
}

/**
 * The view of one consumer group: its state, its members with their partitions, the lag of each partition, and the
 * reset of the committed offsets.
 */
class KafkaGroupEditor(project: Project, file: SourceFile) : SourceEditor(project, file) {
  private val group = file.node!!.path.getValue(KAFKA_GROUP)
  private val summary = JBLabel().apply { border = JBUI.Borders.empty(4, 8) }
  private val members = ResultView()
  private val lag = ResultView()

  init {
    val bar = toolbar("ReStudioKafkaGroup", listOf(
      action("data.editor.refresh", AllIcons.Actions.Refresh) { load() }.withShortcut(DataShortcut.REFRESH, content),
      action("kafka.reset.action", AllIcons.Actions.Rollback) { reset() },
    ), lag.table)
    content.add(JPanel(BorderLayout()).apply {
      add(bar, BorderLayout.WEST)
      add(summary, BorderLayout.CENTER)
    }, BorderLayout.NORTH)
    content.add(JBSplitter(true, 0.35f).apply {
      firstComponent = titled(DataBundle.message("kafka.group.members"), JBScrollPane(members.table))
      secondComponent = titled(DataBundle.message("kafka.group.lag"), JBScrollPane(lag.table))
    }, BorderLayout.CENTER)
    load()
  }

  private fun titled(title: String, component: JComponent) = JPanel(BorderLayout()).apply {
    add(JBLabel(title).apply { border = JBUI.Borders.empty(4, 8) }, BorderLayout.NORTH)
    add(component, BorderLayout.CENTER)
  }

  private fun load() {
    background({ KafkaData(it).group(group) }) { info ->
      summary.text = DataBundle.message("kafka.group.summary", info.state, info.coordinator, info.members.size,
                                        info.lag.sumOf { it[4]?.toLongOrNull() ?: 0 })
      members.set(dev.restudio.data.api.QueryResult.Table(
        listOf("member", "client", "host", "partitions"),
        info.members.map { listOf(it.memberId, it.clientId, it.host, it.partitions) }, false, 0,
      ))
      lag.set(dev.restudio.data.api.QueryResult.Table(listOf("topic", "partition", "committed", "end", "lag"), info.lag, false, 0))
    }
  }

  private fun reset() {
    val topics = (0 until lag.model.rowCount).mapNotNull { lag.model.valueOrNull(it, 0) }.distinct()
    val dialog = KafkaResetDialog(project, group, topics)
    if (!dialog.showAndGet()) return
    background({ KafkaData(it).resetPlan(group, dialog.target, dialog.value, dialog.topic, dialog.partition) }) { plan ->
      if (!confirm(plan) || !allowWrite(confirmed = true)) return@background
      background({ KafkaData(it).reset(group, plan) }) { load() }
    }
  }

  private fun confirm(plan: List<OffsetChange>): Boolean {
    val lines = plan.take(MAX_LINES).joinToString("\n") {
      "${it.partition.topic()}[${it.partition.partition()}]: ${it.current ?: "-"} → ${it.target}"
    } + if (plan.size > MAX_LINES) "\n" + DataBundle.message("danger.more", plan.size - MAX_LINES) else ""
    return Messages.showYesNoDialog(project, DataBundle.message("kafka.reset.confirm", group, lines), DataBundle.message("kafka.reset.action"),
                                    Messages.getWarningIcon()) == Messages.YES
  }

  override val loadedRows: Int get() = lag.model.rowCount

  override fun getPreferredFocusedComponent(): JComponent = lag.table

  companion object {
    private const val MAX_LINES = 20
  }
}

/** The choice of an offset reset: the topic (or all), the partition (or all), and the target. */
class KafkaResetDialog(project: Project, group: String, topics: List<String>) : DialogWrapper(project) {
  private val topicBox = ComboBox(DefaultComboBoxModel((listOf("") + topics).toTypedArray())).apply {
    isEditable = true
    renderer = textRenderer { it.ifEmpty { DataBundle.message("kafka.reset.topics.all") } }
  }
  private val partitionField = JBTextField(6).apply { emptyText.text = DataBundle.message("kafka.partition.all") }
  private val targetBox = ComboBox(DefaultComboBoxModel(ResetTarget.entries.toTypedArray())).apply {
    renderer = textRenderer { DataBundle.message("kafka.reset.target." + it.name.lowercase()) }
  }
  private val valueField = JBTextField(24)

  init {
    title = DataBundle.message("kafka.reset.title", group)
    targetBox.addActionListener { updateValue() }
    updateValue()
    init()
  }

  private fun updateValue() {
    valueField.isEnabled = targetBox.item == ResetTarget.OFFSET || targetBox.item == ResetTarget.TIMESTAMP
    valueField.emptyText.text = if (targetBox.item == ResetTarget.TIMESTAMP) Instant.now().minusSeconds(3600).toString() else ""
  }

  override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
    .addLabeledComponent(DataBundle.message("kafka.reset.topic"), topicBox)
    .addLabeledComponent(DataBundle.message("kafka.browse.partition"), partitionField)
    .addLabeledComponent(DataBundle.message("kafka.reset.target"), targetBox)
    .addLabeledComponent(DataBundle.message("kafka.reset.value"), valueField)
    .panel

  override fun doValidate(): ValidationInfo? {
    if (partitionField.text.isNotBlank() && partitionField.text.trim().toIntOrNull() == null) {
      return ValidationInfo(DataBundle.message("kafka.error.partition"), partitionField)
    }
    if (partitionField.text.isNotBlank() && topic == null) return ValidationInfo(DataBundle.message("kafka.error.partition.topic"), topicBox)
    return runCatching { value }.exceptionOrNull()?.let { ValidationInfo(it.message.orEmpty(), valueField) }
  }

  val topic: String? get() = (topicBox.editor.item as? String ?: topicBox.item)?.trim()?.ifEmpty { null }
  val partition: Int? get() = partitionField.text.trim().toIntOrNull()
  val target: ResetTarget get() = targetBox.item ?: ResetTarget.EARLIEST

  /** The offset, or the epoch milliseconds of the time. */
  val value: Long?
    get() = when (target) {
      ResetTarget.OFFSET -> requireNotNull(valueField.text.trim().toLongOrNull()) { DataBundle.message("kafka.error.offset") }
      ResetTarget.TIMESTAMP -> runCatching { Instant.parse(valueField.text.trim()).toEpochMilli() }
        .getOrElse { throw IllegalArgumentException(DataBundle.message("kafka.error.timestamp")) }
      else -> null
    }
}
