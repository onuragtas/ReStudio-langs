package dev.restudio.data.ui

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.EditorTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.QueryResult
import dev.restudio.data.model.DataSessions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Dimension
import java.beans.PropertyChangeListener
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel

/** The editor tabs of MongoDB, Kafka and Elasticsearch. */
enum class SourceTab { MONGO_COLLECTION, MONGO_SERVER, KAFKA_TOPIC, KAFKA_GROUP, ELASTIC_INDEX, LOGS, GRAYLOG_DASHBOARD, GRAFANA_QUERY, GRAFANA_DASHBOARD, GRAFANA_ALERTS, K8S_LIST, K8S_RESOURCE, K8S_FORWARDS, RABBIT_OVERVIEW, RABBIT_LIST, RABBIT_QUEUE, RABBIT_EXCHANGE }

/** One editor tab of a MongoDB, Kafka or Elasticsearch object. It is not a file on disk. */
class SourceFile(val tab: SourceTab, val connectionId: String, val connectionName: String, val node: DataNode?, title: String) :
  LightVirtualFile(title, PlainTextFileType.INSTANCE, "") {
  init {
    isWritable = false
  }

  override fun equals(other: Any?) = other is SourceFile && other.tab == tab && other.connectionId == connectionId && other.node?.path == node?.path
  override fun hashCode() = (tab.hashCode() * 31 + connectionId.hashCode()) * 31 + node?.path.hashCode()

  companion object {
    /** Opens the tab, or selects it when it is open. */
    fun open(project: Project, tab: SourceTab, connectionId: String, connectionName: String, node: DataNode?, title: String) {
      val file = SourceFile(tab, connectionId, connectionName, node, title)
      val open = FileEditorManager.getInstance(project).openFiles.filterIsInstance<SourceFile>().firstOrNull { it == file }
      OpenFileDescriptor(project, open ?: file).navigate(true)
    }
  }
}

class SourceEditorProvider : FileEditorProvider, DumbAware {
  override fun accept(project: Project, file: VirtualFile): Boolean = file is SourceFile
  override fun createEditor(project: Project, file: VirtualFile): FileEditor {
    val source = file as SourceFile
    return when (source.tab) {
      SourceTab.MONGO_COLLECTION -> MongoCollectionEditor(project, source)
      SourceTab.MONGO_SERVER -> MongoServerEditor(project, source)
      SourceTab.KAFKA_TOPIC -> KafkaTopicEditor(project, source)
      SourceTab.KAFKA_GROUP -> KafkaGroupEditor(project, source)
      SourceTab.ELASTIC_INDEX -> ElasticIndexEditor(project, source)
      SourceTab.LOGS -> dev.restudio.data.logs.ui.LogViewEditor(project, source)
      SourceTab.GRAYLOG_DASHBOARD -> GraylogDashboardEditor(project, source)
      SourceTab.GRAFANA_QUERY -> GrafanaQueryEditor(project, source)
      SourceTab.GRAFANA_DASHBOARD -> GrafanaDashboardEditor(project, source)
      SourceTab.GRAFANA_ALERTS -> GrafanaAlertsEditor(project, source)
      SourceTab.K8S_LIST -> KubeListEditor(project, source)
      SourceTab.K8S_RESOURCE -> KubeResourceEditor(project, source)
      SourceTab.K8S_FORWARDS -> KubeForwardsEditor(project, source)
      SourceTab.RABBIT_OVERVIEW -> RabbitOverviewEditor(project, source)
      SourceTab.RABBIT_LIST -> RabbitListEditor(project, source)
      SourceTab.RABBIT_QUEUE -> RabbitQueueEditor(project, source)
      SourceTab.RABBIT_EXCHANGE -> RabbitExchangeEditor(project, source)
    }
  }

  override fun getEditorTypeId(): String = "restudio-source"
  override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/** The shared parts of the source editors: the frame of the connection color, background calls and toolbar actions. */
abstract class SourceEditor(protected val project: Project, protected val file: SourceFile) : UserDataHolderBase(), FileEditor {
  protected val sessions = DataSessions.getInstance(project)
  protected val content = JPanel(BorderLayout())
  private val framed by lazy { ConnectionDecor.frame(content, file.connectionId, this) }

  /**
   * Runs [block] with the session in the background, then [done] on the EDT. An error goes to [failed], or else to an
   * error dialog.
   */
  protected fun <T> background(block: (DataSession) -> T, failed: ((Throwable) -> Unit)? = null, done: (T) -> Unit) {
    sessions.scope.launch {
      val result = runCatching { sessions.use(file.connectionId, block) }
      withContext(Dispatchers.EDT) {
        result.onSuccess(done)
        result.onFailure { e -> failed?.invoke(e) ?: showError(e) }
      }
    }
  }

  protected fun showError(e: Throwable) =
    Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, DataBundle.message("source.error.title"))

  /** Checks the write rules of the connection. Call it on the EDT before each change. */
  protected fun allowWrite(confirmed: Boolean = false): Boolean = ConnectionDecor.allowWrite(project, file.connectionId, confirmed)

  protected fun action(key: String, icon: Icon?, enabled: () -> Boolean = { true }, run: () -> Unit): AnAction =
    object : DumbAwareAction(DataBundle.message(key), null, icon) {
      override fun getActionUpdateThread() = ActionUpdateThread.EDT
      override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = enabled()
      }

      override fun actionPerformed(e: AnActionEvent) = run()
    }

  protected fun toolbar(place: String, actions: List<AnAction>, target: JComponent): JComponent =
    ActionManager.getInstance().createActionToolbar(place, DefaultActionGroup(actions), true).also { it.targetComponent = target }.component

  /** The number of rows in the main table, for the tests. */
  internal open val loadedRows: Int get() = 0

  override fun getComponent(): JComponent = framed
  override fun getName(): String = file.name
  override fun setState(state: FileEditorState) = Unit
  override fun isModified(): Boolean = false
  override fun isValid(): Boolean = true
  override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit
  override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit
  override fun getFile(): VirtualFile = file
  override fun dispose() = Unit
}

/** A read-only table of a [QueryResult.Table], with the cell renderer of the result tables. */
class ResultView {
  val model = ResultTableModel()
  val table = JBTable(model).apply {
    autoResizeMode = JBTable.AUTO_RESIZE_OFF
    setDefaultRenderer(Any::class.java, ResultCellRenderer(this@ResultView.model))
    emptyText.text = DataBundle.message("console.no.result")
  }

  fun set(result: QueryResult.Table?) {
    model.set(result)
    TableColumns.fit(table)
  }

  /** The text of the cell [column] in the selected row, or null. */
  fun selected(column: Int): String? {
    val row = table.selectedRow.takeIf { it >= 0 } ?: return null
    return model.valueOrNull(table.convertRowIndexToModel(row), column)
  }

  /** The texts of the cell [column] in the selected rows. */
  fun selectedAll(column: Int): List<String?> = table.selectedRows.map { model.valueOrNull(table.convertRowIndexToModel(it), column) }
}

/** A read-only text view with the highlighting of [extension], for example the JSON view of documents. */
class TextView(private val project: Project, parent: com.intellij.openapi.Disposable) : JPanel(BorderLayout()), com.intellij.openapi.Disposable {
  private val document = EditorFactory.getInstance().createDocument("")
  private val editor = EditorFactory.getInstance().createViewer(document, project) as EditorEx

  init {
    Disposer.register(parent, this)
    editor.settings.isLineNumbersShown = true
    editor.settings.isFoldingOutlineShown = true
    add(editor.component, BorderLayout.CENTER)
  }

  fun show(text: String, extension: String) {
    val fileType = FileTypeManager.getInstance().getFileTypeByExtension(extension).takeUnless { it.isBinary } ?: PlainTextFileType.INSTANCE
    editor.highlighter = EditorHighlighterFactory.getInstance().createEditorHighlighter(project, fileType)
    runWriteAction { document.setText(text.replace("\r\n", "\n")) }
  }

  val text: String get() = document.text

  override fun dispose() {
    EditorFactory.getInstance().releaseEditor(editor)
  }
}

/** A JSON editor field for the dialogs. */
fun jsonField(project: Project, text: String = "", rows: Int = 12): EditorTextField {
  val fileType = FileTypeManager.getInstance().getFileTypeByExtension("json").takeUnless { it.isBinary } ?: PlainTextFileType.INSTANCE
  return EditorTextField(EditorFactory.getInstance().createDocument(text), project, fileType, false, false).apply {
    preferredSize = Dimension(JBUI.scale(560), JBUI.scale(rows * 18))
    addSettingsProvider { it.settings.isLineNumbersShown = true }
  }
}

/** A dialog with one JSON editor. [check] reads the text and throws an error with a message when the text is wrong. */
class JsonDialog(
  project: Project,
  title: String,
  private val label: String,
  text: String,
  private val check: (String) -> Unit,
) : DialogWrapper(project) {
  val editorField = jsonField(project, text)

  init {
    this.title = title
    init()
  }

  override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
    add(JBLabel(label), BorderLayout.NORTH)
    add(editorField, BorderLayout.CENTER)
  }

  override fun getPreferredFocusedComponent(): JComponent = editorField

  override fun doValidate(): com.intellij.openapi.ui.ValidationInfo? = try {
    check(editorField.text)
    null
  }
  catch (e: Exception) {
    com.intellij.openapi.ui.ValidationInfo(e.message ?: e.javaClass.simpleName, editorField)
  }

  val text: String get() = editorField.text
}

/** A list renderer that shows [text] of each item, and [nullText] for a null item. */
fun <T> textRenderer(nullText: String = "", text: (T) -> String): javax.swing.ListCellRenderer<T?> =
  com.intellij.ui.dsl.listCellRenderer.textListCellRenderer(nullText, text)
