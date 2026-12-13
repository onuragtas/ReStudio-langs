package dev.restudio.data.ai

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataPasswords
import dev.restudio.data.model.DataSessions
import dev.restudio.data.ui.DataConsoleEditor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JComponent

/** The AI actions of a console: a query from a question, the explanation of a query and of an error. */
object AiActions {
  /** The AI group of the console toolbar. Its actions are hidden while the AI is off. */
  fun group(console: DataConsoleEditor): DefaultActionGroup {
    val generate = GenerateQuery(console)
    generate.registerCustomShortcutSet(CustomShortcutSet.fromString("meta alt G", "control alt G"), console.editor.contentComponent)
    return DefaultActionGroup(DataBundle.message("ai.group"), true).apply {
      templatePresentation.icon = AllIcons.Actions.Lightning
      add(generate)
      add(ExplainQuery(console))
      add(ExplainError(console))
      addSeparator()
      add(OpenSettings())
    }
  }

  /** Asks the AI for a query and puts it below the line at the caret. It never runs the query. */
  class GenerateQuery(private val console: DataConsoleEditor) :
    DumbAwareAction(DataBundle.message("ai.generate"), DataBundle.message("ai.generate.description"), AllIcons.Actions.Lightning) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = AiSettings.enabled
    }

    override fun actionPerformed(e: AnActionEvent) {
      val project = e.project ?: return
      if (!checkEnabled(project)) return
      // A line `-- ai: question` is the question. Else the user types it.
      val question = AiText.question(console.caretLine())
        ?: Messages.showMultilineInputDialog(project, DataBundle.message("ai.generate.prompt"), DataBundle.message("ai.generate"), "", null, null)
          ?.trim()?.takeIf { it.isNotEmpty() }
        ?: return
      val extension = console.consoleExtension
      AiRun.start(project, console.connectionId, DataBundle.message("ai.generate.progress"), { AiPrompts.generateQuery(it, extension, question) }) { answer ->
        val code = AiText.code(answer)
        if (code.isNotBlank()) console.insertBelowCaretLine(code)
      }
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  /** Explains the selection, or the statement at the caret. */
  class ExplainQuery(private val console: DataConsoleEditor) :
    DumbAwareAction(DataBundle.message("ai.explain.query"), null, AllIcons.Actions.Help) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = AiSettings.enabled
    }

    override fun actionPerformed(e: AnActionEvent) {
      val project = e.project ?: return
      if (!checkEnabled(project)) return
      val query = console.statementAtCaret().takeIf { it.isNotBlank() } ?: return
      val extension = console.consoleExtension
      AiAnswerDialog.show(project, console, DataBundle.message("ai.explain.query.title")) { AiPrompts.explainQuery(it, extension, query) }
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  /** Explains the error of the selected result tab. */
  class ExplainError(private val console: DataConsoleEditor) :
    DumbAwareAction(DataBundle.message("ai.explain.error"), null, AllIcons.General.BalloonError) {
    override fun update(e: AnActionEvent) {
      e.presentation.isVisible = AiSettings.enabled
      e.presentation.isEnabled = AiSettings.enabled && console.lastFailure() != null
    }

    override fun actionPerformed(e: AnActionEvent) {
      val project = e.project ?: return
      if (!checkEnabled(project)) return
      val (query, error) = console.lastFailure() ?: return
      val extension = console.consoleExtension
      AiAnswerDialog.show(project, console, DataBundle.message("ai.explain.error.title")) { AiPrompts.explainError(it, extension, query, error) }
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private class OpenSettings : DumbAwareAction(DataBundle.message("ai.settings.open")) {
    override fun actionPerformed(e: AnActionEvent) {
      ShowSettingsUtil.getInstance().showSettingsDialog(e.project, AiConfigurable::class.java)
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  /** Tells the user that the AI is off. Gives true when it is on. */
  private fun checkEnabled(project: Project): Boolean {
    if (AiSettings.enabled) return true
    Messages.showInfoMessage(project, DataBundle.message("ai.off"), DataBundle.message("ai.group"))
    return false
  }
}

/** Runs one AI request with the schema of a connection, in the background with a progress. */
object AiRun {
  /**
   * Reads the schema of [connectionId] as its [AiAccess] allows, sends the request of [build] and gives the answer to
   * [onDone] on the EDT. [onText] gets the parts of the answer on the EDT while they arrive. An error shows a message.
   */
  fun start(
    project: Project,
    connectionId: String,
    title: String,
    build: (SchemaContext) -> AiRequest,
    onText: (String) -> Unit = {},
    onDone: (String) -> Unit,
  ): Job? {
    val config = DataConnections.getInstance().find(connectionId) ?: return null
    val sessions = DataSessions.getInstance(project)
    return sessions.scope.launch {
      try {
        withBackgroundProgress(project, title) {
          val password = withContext(Dispatchers.IO) { DataPasswords.get(connectionId) }
          val context = if (config.effectiveAiAccess.allows(AiAccess.NAMES)) {
            sessions.use(connectionId) { SchemaContextReader.read(config, it, password) }
          }
          else SchemaContext(config.kind, AiAccess.NONE, hidden = SchemaContextReader.hiddenTexts(config, password))
          val request = build(context)
          val job = currentCoroutineContext().job
          val answer = withContext(Dispatchers.IO) {
            AiClient.fromSettings().complete(request, { !job.isActive }) { part ->
              ApplicationManager.getApplication().invokeLater { onText(part) }
            }
          }
          withContext(Dispatchers.EDT) { onDone(answer) }
        }
      }
      catch (e: CancellationException) {
        throw e
      }
      catch (e: Exception) {
        withContext(Dispatchers.EDT) { Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, title) }
      }
    }
  }
}

/**
 * Shows an AI answer as plain text while it arrives. The dialog does not block the IDE. Its button puts the code block
 * of the answer into the console.
 */
class AiAnswerDialog private constructor(project: Project, private val console: DataConsoleEditor, title: String) :
  DialogWrapper(project, null, false, IdeModalityType.MODELESS) {
  private val area = JBTextArea().apply {
    isEditable = false
    lineWrap = true
    wrapStyleWord = true
    text = DataBundle.message("ai.waiting")
    border = JBUI.Borders.empty(8)
  }
  private val markdown = StringBuilder()
  private var job: Job? = null
  private val insertAction = object : AbstractAction(DataBundle.message("ai.insert.code")) {
    override fun actionPerformed(e: ActionEvent) {
      val code = AiText.code(markdown.toString())
      if (code.isNotBlank()) console.insertBelowCaretLine(code)
    }
  }

  init {
    this.title = title
    insertAction.isEnabled = false
    init()
  }

  override fun createCenterPanel(): JComponent = JBScrollPane(area).apply { preferredSize = JBUI.size(720, 460) }

  override fun createActions(): Array<Action> = arrayOf(insertAction, cancelAction.apply { putValue(Action.NAME, DataBundle.message("ai.close")) })

  private fun append(part: String) {
    markdown.append(part)
    area.text = AiText.plain(markdown.toString())
  }

  private fun done(answer: String) {
    markdown.setLength(0)
    markdown.append(answer)
    area.text = AiText.plain(answer).ifBlank { DataBundle.message("ai.empty") }
    area.caretPosition = 0
    insertAction.isEnabled = answer.contains("```")
  }

  override fun dispose() {
    job?.cancel()
    super.dispose()
  }

  companion object {
    fun show(project: Project, console: DataConsoleEditor, title: String, build: (SchemaContext) -> AiRequest) {
      val dialog = AiAnswerDialog(project, console, title)
      dialog.show()
      dialog.job = AiRun.start(project, console.connectionId, title, build, { if (!dialog.isDisposed) dialog.append(it) }) {
        if (!dialog.isDisposed) dialog.done(it)
      }
    }
  }
}
