package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.elastic.ElasticIndexData
import dev.restudio.data.elastic.ElasticSession
import dev.restudio.data.kafka.KafkaData
import dev.restudio.data.logs.ui.LogViewEditor
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.DataSessions
import dev.restudio.data.rabbitmq.RabbitSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.tree.DefaultMutableTreeNode

/**
 * Opens [node] of a MongoDB, Kafka or Elasticsearch connection in its editor, and gives true. Gives false for the
 * other nodes: a MongoDB collection or view, a Kafka topic and an Elasticsearch index have an editor.
 */
internal fun openSourceNode(project: Project, config: ConnectionConfig, node: DataNode): Boolean {
  val tab = when {
    config.kind == DataKind.MONGODB && (node.kind == NodeKind.COLLECTION || node.kind == NodeKind.VIEW) -> SourceTab.MONGO_COLLECTION
    config.kind == DataKind.KAFKA && node.kind == NodeKind.COLLECTION && node.path.containsKey(KAFKA_TOPIC) -> SourceTab.KAFKA_TOPIC
    config.kind == DataKind.ELASTICSEARCH && node.kind == NodeKind.COLLECTION -> SourceTab.ELASTIC_INDEX
    config.kind.hasLogs && node.kind == NodeKind.VIEW && node.path.containsKey(LogViewEditor.STREAM) -> SourceTab.LOGS
    config.kind == DataKind.KIBANA && node.kind == NodeKind.COLLECTION -> return openLogs(project, config, node)
    config.kind == DataKind.GRAYLOG && node.path.containsKey(dev.restudio.data.graylog.GraylogSession.DASHBOARD) -> SourceTab.GRAYLOG_DASHBOARD
    config.kind == DataKind.GRAFANA && node.path.containsKey(dev.restudio.data.grafana.GrafanaSession.DATASOURCE) -> SourceTab.GRAFANA_QUERY
    config.kind == DataKind.GRAFANA && node.path.containsKey(dev.restudio.data.grafana.GrafanaSession.DASHBOARD) -> SourceTab.GRAFANA_DASHBOARD
    config.kind == DataKind.GRAFANA && node.path.containsKey(dev.restudio.data.grafana.GrafanaSession.ALERTS) -> SourceTab.GRAFANA_ALERTS
    config.kind == DataKind.KUBERNETES && node.path.containsKey(dev.restudio.data.k8s.KubernetesSession.NAME) -> SourceTab.K8S_RESOURCE
    config.kind == DataKind.KUBERNETES && node.path.containsKey(dev.restudio.data.k8s.KubernetesSession.KIND) -> SourceTab.K8S_LIST
    config.kind == DataKind.KUBERNETES && node.path.containsKey(dev.restudio.data.k8s.KubernetesSession.FORWARDS) -> SourceTab.K8S_FORWARDS
    config.kind == DataKind.RABBITMQ && node.path.containsKey(RabbitSession.QUEUE) -> SourceTab.RABBIT_QUEUE
    config.kind == DataKind.RABBITMQ && node.path.containsKey(RabbitSession.EXCHANGE) -> SourceTab.RABBIT_EXCHANGE
    config.kind == DataKind.RABBITMQ && node.path[RabbitSession.FOLDER] == RabbitSession.OVERVIEW -> SourceTab.RABBIT_OVERVIEW
    config.kind == DataKind.RABBITMQ && node.path.containsKey(RabbitSession.FOLDER) -> SourceTab.RABBIT_LIST
    else -> return false
  }
  // A list of a virtual host shows the virtual host in its title, because each virtual host has the same lists.
  val vhost = node.path[RabbitSession.VHOST]?.takeIf { tab == SourceTab.RABBIT_LIST }
  SourceFile.open(project, tab, config.id, config.name, node, if (vhost != null) "${node.name} ($vhost)" else node.name)
  return true
}

/** Opens the log view of the index of [node]. The view searches all indices of the same pattern. */
internal fun openLogs(project: Project, config: ConnectionConfig, node: DataNode): Boolean {
  val index = node.path[ElasticSession.INDEX] ?: node.name
  val pattern = dev.restudio.data.logs.ElasticLogs.patternOf(index)
  SourceFile.open(project, SourceTab.LOGS, config.id, config.name, DataNode(NodeKind.VIEW, pattern, mapOf(LogViewEditor.STREAM to pattern)), pattern)
  return true
}

/**
 * The tree actions of MongoDB, Kafka and Elasticsearch: the MongoDB server tab, the Kafka produce dialog and consumer
 * group view, and the create and delete of an Elasticsearch index.
 */
object SourceActions {
  fun create(explorer: DataExplorer): List<AnAction> = listOf(
    MongoServerAction(explorer), KafkaProduceAction(explorer), KafkaGroupAction(explorer), ElasticCreateIndexAction(explorer),
    ElasticDeleteIndexAction(explorer), OpenLogsAction(explorer),
  )

  private abstract class SourceAction(protected val explorer: DataExplorer, key: String, icon: Icon?) :
    DumbAwareAction(DataBundle.message(key), null, icon) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
      e.presentation.isEnabledAndVisible = explorer.tree.selectionCount == 1 && explorer.selection()?.let { (config, node, _) -> accepts(config, node) } == true
    }

    abstract fun accepts(config: ConnectionConfig, node: DataNode?): Boolean

    protected val project: Project get() = explorer.project

    /** Runs [block] with the session of [config] in the background, then [done] on the EDT. An error shows in a dialog. */
    protected fun <T> background(config: ConnectionConfig, block: (DataSession) -> T, done: (T) -> Unit) {
      val sessions = DataSessions.getInstance(project)
      sessions.scope.launch {
        val result = runCatching { sessions.use(config.id, block) }
        withContext(Dispatchers.EDT) {
          result.onSuccess(done)
          result.onFailure { Messages.showErrorDialog(project, it.message ?: it.javaClass.simpleName, DataBundle.message("source.error.title")) }
        }
      }
    }

    /** The tree row of the connection of [row]. */
    protected fun connectionRow(row: DefaultMutableTreeNode): DefaultMutableTreeNode {
      var current: DefaultMutableTreeNode = row
      while (current.userObject !is ConnectionItem) current = current.parent as? DefaultMutableTreeNode ?: return row
      return current
    }
  }

  /** Opens an Elasticsearch index pattern in the log view. */
  private class OpenLogsAction(explorer: DataExplorer) : SourceAction(explorer, "logs.open.action", AllIcons.Actions.ShowAsTree) {
    override fun accepts(config: ConnectionConfig, node: DataNode?) =
      (config.kind == DataKind.ELASTICSEARCH || config.kind == DataKind.KIBANA) && node?.kind == NodeKind.COLLECTION

    override fun actionPerformed(e: AnActionEvent) {
      val (config, node, _) = explorer.selection() ?: return
      openLogs(project, config, node ?: return)
    }
  }

  private class MongoServerAction(explorer: DataExplorer) : SourceAction(explorer, "mongo.server.action", AllIcons.Nodes.DataSchema) {
    override fun accepts(config: ConnectionConfig, node: DataNode?) = config.kind == DataKind.MONGODB

    override fun actionPerformed(e: AnActionEvent) {
      val (config, _, _) = explorer.selection() ?: return
      SourceFile.open(project, SourceTab.MONGO_SERVER, config.id, config.name, null, DataBundle.message("mongo.server.tab", config.name))
    }
  }

  private class KafkaProduceAction(explorer: DataExplorer) : SourceAction(explorer, "kafka.produce.action", AllIcons.Actions.Upload) {
    override fun accepts(config: ConnectionConfig, node: DataNode?) =
      config.kind == DataKind.KAFKA && node?.kind == NodeKind.COLLECTION && node.path.containsKey(KAFKA_TOPIC)

    override fun actionPerformed(e: AnActionEvent) {
      val (config, node, _) = explorer.selection() ?: return
      val topic = node?.path?.get(KAFKA_TOPIC) ?: return
      background(config, { KafkaData(it).partitions(topic) }) { partitions ->
        val dialog = KafkaProduceDialog(project, topic, partitions)
        if (!dialog.showAndGet() || !ConnectionDecor.allowWrite(project, config.id)) return@background
        val message = dialog.message()
        background(config, { KafkaData(it).produce(message) }) { (partition, offset) ->
          Messages.showInfoMessage(project, DataBundle.message("kafka.sent", partition, offset), DataBundle.message("kafka.produce.action"))
        }
      }
    }
  }

  private class KafkaGroupAction(explorer: DataExplorer) : SourceAction(explorer, "kafka.group.action", AllIcons.Nodes.Related) {
    override fun accepts(config: ConnectionConfig, node: DataNode?) = config.kind == DataKind.KAFKA && node?.path?.containsKey(KAFKA_GROUP) == true

    override fun actionPerformed(e: AnActionEvent) {
      val (config, node, _) = explorer.selection() ?: return
      val group = node?.path?.get(KAFKA_GROUP) ?: return
      val groupNode = DataNode(NodeKind.OTHER, group, mapOf(KAFKA_GROUP to group))
      SourceFile.open(project, SourceTab.KAFKA_GROUP, config.id, config.name, groupNode, DataBundle.message("kafka.group.tab", group))
    }
  }

  private class ElasticCreateIndexAction(explorer: DataExplorer) : SourceAction(explorer, "elastic.index.create", AllIcons.General.Add) {
    override fun accepts(config: ConnectionConfig, node: DataNode?) = config.kind == DataKind.ELASTICSEARCH

    override fun actionPerformed(e: AnActionEvent) {
      val (config, _, row) = explorer.selection() ?: return
      val dialog = CreateIndexDialog(project)
      if (!dialog.showAndGet() || !ConnectionDecor.allowWrite(project, config.id)) return
      val name = dialog.name
      val body = dialog.body
      background(config, { ElasticIndexData.createIndex(it, name, body) }) { explorer.refresh(connectionRow(row)) }
    }
  }

  private class ElasticDeleteIndexAction(explorer: DataExplorer) : SourceAction(explorer, "elastic.index.delete", AllIcons.General.Remove) {
    override fun accepts(config: ConnectionConfig, node: DataNode?) = config.kind == DataKind.ELASTICSEARCH && node?.kind == NodeKind.COLLECTION

    override fun update(e: AnActionEvent) {
      e.presentation.isEnabledAndVisible = explorer.selectedObjects(::accepts) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
      val (config, rows) = explorer.selectedObjects(::accepts) ?: return
      val indices = rows.mapNotNull { (it.userObject as? NodeItem)?.node?.path?.get(ElasticSession.INDEX) }.ifEmpty { return }
      val question = indices.singleOrNull()?.let { DataBundle.message("elastic.index.delete.confirm", it) }
                     ?: DataBundle.message("elastic.index.delete.confirm.many", indices.size, TreeBulk.list(indices))
      if (Messages.showYesNoDialog(project, question, DataBundle.message("elastic.index.delete"), Messages.getWarningIcon()) != Messages.YES) return
      if (!ConnectionDecor.allowWrite(project, config.id, confirmed = true)) return
      background(config, { session -> TreeBulk.run(indices) { ElasticIndexData.deleteIndex(session, it) } }) { result ->
        explorer.refresh(connectionRow(rows.first()))
        TreeBulk.showErrors(project, result, DataBundle.message("source.error.title")) { it }
      }
    }
  }

  /** The name, the settings and the mappings of a new index. */
  private class CreateIndexDialog(project: Project) : DialogWrapper(project) {
    private val nameField = JBTextField(30)
    private val settingsField = jsonField(project, "{\n  \"number_of_shards\": 1,\n  \"number_of_replicas\": 0\n}", 6)
    private val mappingsField = jsonField(project, "{\n  \"properties\": {\n    \n  }\n}", 10)

    init {
      title = DataBundle.message("elastic.index.create")
      init()
    }

    override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
      .addLabeledComponent(DataBundle.message("elastic.index.name"), nameField)
      .addLabeledComponent(DataBundle.message("elastic.index.settings"), settingsField, true)
      .addLabeledComponent(DataBundle.message("elastic.index.mappings"), mappingsField, true)
      .panel

    override fun getPreferredFocusedComponent(): JComponent = nameField

    override fun doValidate(): ValidationInfo? {
      if (nameField.text.isBlank()) return ValidationInfo(DataBundle.message("elastic.index.name.empty"), nameField)
      return runCatching { body }.exceptionOrNull()?.let { ValidationInfo(it.message.orEmpty(), mappingsField) }
    }

    val name: String get() = nameField.text.trim()
    val body: String get() = ElasticIndexData.createBody(settingsField.text, mappingsField.text)
  }
}
