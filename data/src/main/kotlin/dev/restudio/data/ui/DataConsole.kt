package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorOpenRequest
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.api.QueryResult
import dev.restudio.data.completion.DataCompletionCache
import dev.restudio.data.model.ConsoleStore
import dev.restudio.data.model.DataSessions
import dev.restudio.data.model.ResultExport
import dev.restudio.data.model.StatementSplitter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.intellij.openapi.application.EDT
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.beans.PropertyChangeListener
import java.io.IOException
import java.nio.file.Files
import javax.swing.JComponent
import javax.swing.JPanel

/** The console of one connection. It is not a file on disk; [ConsoleStore] keeps its text. */
class DataConsoleFile(val connectionId: String, connectionName: String, extension: String, text: String) :
  LightVirtualFile("$connectionName.$extension", FileTypeManager.getInstance().getFileTypeByExtension(extension), text) {
  init {
    isWritable = true
  }
}

class DataConsoleEditorProvider : FileEditorProvider, DumbAware {
  override fun accept(project: Project, file: VirtualFile): Boolean = file is DataConsoleFile

  override fun createEditor(project: Project, file: VirtualFile): FileEditor = DataConsoleEditor(project, file as DataConsoleFile)

  override fun getEditorTypeId(): String = "restudio-data-console"

  override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/** A SQL or command editor at the top and the result of the last run at the bottom. */
class DataConsoleEditor(private val project: Project, private val file: DataConsoleFile) : UserDataHolderBase(), FileEditor {
  private val document = FileDocumentManager.getInstance().getDocument(file) ?: error("The console has no document")
  val editor: EditorEx = EditorFactory.getInstance().createEditor(document, project, file, false) as EditorEx
  private val status = JBLabel(DataBundle.message("console.hint")).apply { border = JBUI.Borders.empty(4, 8) }
  private val tableModel = ResultTableModel()
  private val table = JBTable(tableModel).apply {
    autoResizeMode = JBTable.AUTO_RESIZE_OFF
    emptyText.text = DataBundle.message("console.no.result")
    setDefaultRenderer(Any::class.java, ResultCellRenderer(tableModel))
    putClientProperty("terminateEditOnFocusLost", true)
  }
  private var running: Job? = null
  private val lastTable: QueryResult.Table? get() = tableModel.table

  /** The statement of the last result, to read the rows again after a submit. */
  private var lastText: String? = null
  private val component: JComponent

  init {
    editor.settings.isLineNumbersShown = true
    DataCompletionCache.getInstance(project).request(file.connectionId)
    val run = RunAction()
    run.registerCustomShortcutSet(CustomShortcutSet.fromString("meta ENTER", "control ENTER"), editor.contentComponent)
    val toolbar = ActionManager.getInstance().createActionToolbar("ReStudioDataConsole", DefaultActionGroup(run), true)
    toolbar.targetComponent = editor.contentComponent

    val resultToolbar = ActionManager.getInstance().createActionToolbar("ReStudioDataResult", DefaultActionGroup(DeleteRowsAction(), RevertAction(), SubmitAction(), Separator.getInstance(), CopyAction(), ExportAction()), true)
    resultToolbar.targetComponent = table
    val header = JPanel(BorderLayout()).apply {
      add(status, BorderLayout.CENTER)
      add(resultToolbar.component, BorderLayout.EAST)
    }
    val results = JPanel(BorderLayout()).apply {
      add(header, BorderLayout.NORTH)
      add(JBScrollPane(table), BorderLayout.CENTER)
    }
    val top = JPanel(BorderLayout()).apply {
      add(toolbar.component, BorderLayout.NORTH)
      add(editor.component, BorderLayout.CENTER)
    }
    component = JBSplitter(true, 0.45f).apply {
      firstComponent = top
      secondComponent = results
    }
  }

  /** Runs the selection, or the statement at the caret. */
  fun runAtCaret() {
    val selection = editor.selectionModel
    val text = if (selection.hasSelection()) selection.selectedText.orEmpty().trim()
    else StatementSplitter.at(document.charsSequence, editor.caretModel.offset, linePerStatement = file.extension in LINE_CONSOLES, requests = file.extension == "es")
      ?.substring(document.text).orEmpty()
    if (text.isBlank()) return
    run(text)
  }

  fun run(text: String): Job {
    running?.cancel()
    saveText()
    lastText = text
    status.text = DataBundle.message("console.running")
    val sessions = DataSessions.getInstance(project)
    return sessions.scope.launch {
      val result = runCatching { sessions.use(file.connectionId) { it.execute(text) } }
      // A changed schema or database changes the completion names.
      if (result.isSuccess && SCHEMA_CHANGE.containsMatchIn(text)) DataCompletionCache.getInstance(project).invalidate(file.connectionId)
      withContext(Dispatchers.EDT) { show(result) }
    }.also { running = it }
  }

  private fun show(result: Result<QueryResult>) {
    if (table.isEditing) table.cellEditor?.cancelCellEditing()
    val value = result.getOrElse { e ->
      status.text = DataBundle.message("console.error", e.message ?: e.javaClass.simpleName)
      tableModel.set(null)
      return
    }
    when (value) {
      is QueryResult.Message -> {
        tableModel.set(null)
        status.text = DataBundle.message("console.message", value.text, value.millis)
      }
      is QueryResult.Table -> {
        tableModel.set(value)
        val rows = if (value.truncated) DataBundle.message("console.rows.truncated", value.rows.size, value.millis)
        else DataBundle.message("console.rows", value.rows.size, value.millis)
        status.text = if (value.editTarget != null) rows + " " + DataBundle.message("console.editable") else rows
      }
    }
  }

  /** Writes the changes of the result table, then reads the rows again. */
  fun submit(): Job? {
    if (table.isEditing) table.cellEditor?.stopCellEditing()
    val target = lastTable?.editTarget ?: return null
    val edits = tableModel.edits()
    if (edits.isEmpty()) return null
    status.text = DataBundle.message("console.saving")
    val sessions = DataSessions.getInstance(project)
    return sessions.scope.launch {
      val result = runCatching { sessions.use(file.connectionId) { it.applyEdits(target, edits) } }
      withContext(Dispatchers.EDT) {
        result.onSuccess { count ->
          val text = lastText
          if (text != null) run(text).invokeOnCompletion { saved(count) } else saved(count)
        }
        result.onFailure { e -> status.text = DataBundle.message("console.error", e.message ?: e.javaClass.simpleName) }
      }
    }
  }

  private fun saved(count: Int) {
    com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
      status.text = DataBundle.message("console.saved", count)
    }
  }

  /** The result table, for the tests. */
  val resultModel: ResultTableModel get() = tableModel

  /** Adds [text] at the end of the console, puts the caret on it and runs it. */
  fun append(text: String) {
    appendText(project, file, text)
    runLast(text)
  }

  /** Puts the caret on the last statement, which [appendText] added, and runs [text]. */
  fun runLast(text: String) {
    editor.caretModel.moveToOffset(document.textLength - 1)
    editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
    run(text)
  }

  /** The text of the status line, for the tests. */
  val statusText: String get() = status.text

  /** The data of the result table, for the tests. */
  fun resultRows(): List<List<Any?>> = (0 until tableModel.rowCount).map { row -> (0 until tableModel.columnCount).map { tableModel.getValueAt(row, it) } }

  fun resultColumns(): List<String> = (0 until tableModel.columnCount).map { tableModel.getColumnName(it) }

  private inner class RunAction : DumbAwareAction(DataBundle.message("action.run.statement"), null, AllIcons.Actions.Execute) {
    override fun actionPerformed(e: AnActionEvent) = runAtCaret()
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private inner class DeleteRowsAction : DumbAwareAction(DataBundle.message("action.delete.rows"), null, AllIcons.General.Remove) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = tableModel.isEditable && table.selectedRows.isNotEmpty()
    }

    override fun actionPerformed(e: AnActionEvent) {
      tableModel.toggleDelete(table.selectedRows.map { table.convertRowIndexToModel(it) }.toIntArray())
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private inner class RevertAction : DumbAwareAction(DataBundle.message("action.revert"), null, AllIcons.Actions.Rollback) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = tableModel.hasChanges
    }

    override fun actionPerformed(e: AnActionEvent) {
      if (table.isEditing) table.cellEditor?.cancelCellEditing()
      tableModel.revert()
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private inner class SubmitAction : DumbAwareAction(DataBundle.message("action.submit"), null, AllIcons.Actions.Commit) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = tableModel.hasChanges || table.isEditing
    }

    override fun actionPerformed(e: AnActionEvent) {
      submit()
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private inner class CopyAction : DumbAwareAction(DataBundle.message("action.copy.csv"), null, AllIcons.Actions.Copy) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = lastTable != null
    }

    override fun actionPerformed(e: AnActionEvent) {
      val table = lastTable ?: return
      CopyPasteManager.getInstance().setContents(StringSelection(ResultExport.csv(table)))
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private inner class ExportAction : DumbAwareAction(DataBundle.message("action.export"), null, AllIcons.ToolbarDecorator.Export) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = lastTable != null
    }

    override fun actionPerformed(e: AnActionEvent) {
      val table = lastTable ?: return
      val descriptor = FileSaverDescriptor(DataBundle.message("export.title"), DataBundle.message("export.description"))
        .apply { withExtensionFilter(DataBundle.message("export.filter"), "csv", "json") }
      val target = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project).save("result.csv") ?: return
      val path = target.file.toPath()
      val text = if (path.fileName.toString().endsWith(".json", ignoreCase = true)) ResultExport.json(table) else ResultExport.csv(table)
      try {
        Files.writeString(path, text)
      }
      catch (ex: IOException) {
        Messages.showErrorDialog(project, ex.message ?: ex.javaClass.simpleName, DataBundle.message("export.title"))
      }
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  override fun getComponent(): JComponent = component
  override fun getPreferredFocusedComponent(): JComponent = editor.contentComponent
  override fun getName(): String = DataBundle.message("console.tab")
  override fun setState(state: FileEditorState) = Unit
  override fun isModified(): Boolean = false
  override fun isValid(): Boolean = !editor.isDisposed
  override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit
  override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit
  override fun getFile(): VirtualFile = file

  private fun saveText() = ConsoleStore.save(file.connectionId, file.extension.orEmpty(), document.text)

  override fun dispose() {
    running?.cancel()
    saveText()
    if (!editor.isDisposed) EditorFactory.getInstance().releaseEditor(editor)
  }

  companion object {
    /** The consoles where each line is one command. */
    val LINE_CONSOLES = setOf("redis", "kafka")
    private val SCHEMA_CHANGE = Regex("""(?i)^\s*(create|alter|drop|rename|use)\b|\.(insertOne|insertMany|drop|createIndex)\(""")

    /**
     * Opens the console of the connection. An open console of the connection is reused; a new one gets the saved text.
     * With [text], the console adds it at the end and runs it.
     */
    suspend fun open(project: Project, connectionId: String, connectionName: String, extension: String, text: String?): DataConsoleEditor? {
      val manager = FileEditorManager.getInstance(project)
      val file = manager.openFiles.filterIsInstance<DataConsoleFile>().firstOrNull { it.connectionId == connectionId && it.extension == extension }
                 ?: DataConsoleFile(connectionId, connectionName, extension, ConsoleStore.load(connectionId, extension))
      val editor = manager.openFile(file, FileEditorOpenRequest.withFocus(true)).allEditors.filterIsInstance<DataConsoleEditor>().firstOrNull()
      if (text != null) {
        appendText(project, file, text)
        editor?.runLast(text)
      }
      return editor
    }

    /** Adds [text] as a new statement at the end of the console file. */
    fun appendText(project: Project, file: DataConsoleFile, text: String) {
      val document = FileDocumentManager.getInstance().getDocument(file) ?: return
      WriteCommandAction.runWriteCommandAction(project) {
        val separator = when {
          document.textLength == 0 -> ""
          document.text.endsWith("\n") -> "\n"
          else -> "\n\n"
        }
        document.insertString(document.textLength, separator + text + "\n")
      }
    }
  }
}
