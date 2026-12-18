package dev.restudio.data.ai.agent

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.ai.AiConfigurable
import dev.restudio.data.ai.AiEndpoint
import dev.restudio.data.ai.AiSecrets
import dev.restudio.data.ai.AiSettings
import dev.restudio.data.ai.mcp.McpService
import dev.restudio.data.ai.mcp.McpTools
import java.awt.BorderLayout
import java.awt.Font
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.AbstractAction
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTextPane
import javax.swing.KeyStroke
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants
import kotlin.io.path.name

/** The tool window "AI Agent": a chat with the coding agent. */
class AgentToolWindowFactory : ToolWindowFactory, DumbAware {
  override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
    val panel = AgentPanel(project)
    val content = ContentFactory.getInstance().createContent(panel, "", false)
    content.setDisposer(panel)
    toolWindow.contentManager.addContent(content)
  }
}

/** The chat panel of the agent. A task runs on a pooled thread. The transcript changes only on the EDT. */
class AgentPanel(private val project: Project) : JPanel(BorderLayout()), Disposable {
  private val transcript = JTextPane().apply {
    isEditable = false
    border = JBUI.Borders.empty(8)
    accessibleContext.accessibleName = DataBundle.message("agent.transcript")
  }
  private val input = JBTextArea(3, 40).apply {
    lineWrap = true
    wrapStyleWord = true
    emptyText.text = DataBundle.message("agent.input.hint")
    accessibleContext.accessibleName = DataBundle.message("agent.input")
  }
  private val send = JButton(DataBundle.message("agent.send"))
  private val status = JBLabel().apply {
    foreground = UIUtil.getContextHelpForeground()
    border = JBUI.Borders.empty(2, 8)
  }
  private val session = AgentSession()
  private val cancelled = AtomicBoolean()
  private val autoAccept = AtomicBoolean()

  @Volatile
  private var running: Future<*>? = null
  private var dataTools: McpTools? = null

  init {
    val group = DefaultActionGroup(
      object : DumbAwareAction(DataBundle.message("agent.new"), null, AllIcons.General.Add) {
        override fun actionPerformed(e: AnActionEvent) = newChat()
        override fun update(e: AnActionEvent) {
          e.presentation.isEnabled = running == null
        }
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
      },
      object : DumbAwareAction(DataBundle.message("agent.stop"), null, AllIcons.Actions.Suspend) {
        override fun actionPerformed(e: AnActionEvent) = cancelled.set(true)
        override fun update(e: AnActionEvent) {
          e.presentation.isEnabled = running != null
        }
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
      },
      object : ToggleAction(DataBundle.message("agent.auto.accept"), DataBundle.message("agent.auto.accept.description"), AllIcons.Actions.Checked), DumbAware {
        override fun isSelected(e: AnActionEvent) = autoAccept.get()
        override fun setSelected(e: AnActionEvent, state: Boolean) = autoAccept.set(state)
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
      },
      object : DumbAwareAction(DataBundle.message("ai.settings.open"), null, AllIcons.General.Settings) {
        override fun actionPerformed(e: AnActionEvent) = ShowSettingsUtil.getInstance().showSettingsDialog(project, AiConfigurable::class.java)
      },
    )
    val toolbar = ActionManager.getInstance().createActionToolbar("ReStudio.Agent", group, true)
    toolbar.targetComponent = this
    add(toolbar.component, BorderLayout.NORTH)
    add(JBScrollPane(transcript), BorderLayout.CENTER)

    send.addActionListener { submit() }
    input.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "agent.send")
    input.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, KeyEvent.SHIFT_DOWN_MASK), "insert-break")
    input.actionMap.put("agent.send", object : AbstractAction() {
      override fun actionPerformed(e: ActionEvent?) = submit()
    })
    val bottom = JPanel(BorderLayout()).apply {
      add(status, BorderLayout.NORTH)
      add(JBScrollPane(input), BorderLayout.CENTER)
      add(send, BorderLayout.EAST)
      border = JBUI.Borders.empty(4)
    }
    add(bottom, BorderLayout.SOUTH)
    status.text = DataBundle.message("agent.status.ready")
  }

  private fun newChat() {
    session.clear()
    transcript.text = ""
    status.text = DataBundle.message("agent.status.ready")
  }

  private fun submit() {
    val task = input.text.trim()
    if (task.isEmpty() || running != null) return
    if (AiSettings.provider !in AgentChat.SUPPORTED) {
      append(DataBundle.message("agent.provider.unsupported") + "\n\n", Style.ERROR)
      return
    }
    input.text = ""
    append(task + "\n\n", Style.USER)
    cancelled.set(false)
    send.isEnabled = false
    status.text = DataBundle.message("agent.status.working")
    running = ApplicationManager.getApplication().executeOnPooledThread { runTask(task) }
  }

  private fun runTask(task: String) {
    val listener = object : AgentListener {
      private var answerStarted = false

      override fun onText(text: String) {
        answerStarted = true
        later { append(text, Style.ANSWER) }
      }

      override fun onAnswer(reply: AgentReply) {
        if (answerStarted) later { append("\n\n", Style.ANSWER) }
        answerStarted = false
        later { status.text = DataBundle.message("agent.status.tokens", session.usedTokens, AiSettings.agentContextTokens) }
      }

      override fun onToolCall(call: AgentToolCall) = later { append("▸ ${call.name} ${summary(call.arguments)}\n", Style.TOOL) }

      override fun onToolResult(call: AgentToolCall, result: AgentToolResult) = later {
        val lines = result.text.lines()
        val shown = lines.take(RESULT_LINES).joinToString("\n") { "   " + it.take(200) }
        val more = if (lines.size > RESULT_LINES) "\n   " + DataBundle.message("agent.more.lines", lines.size - RESULT_LINES) else ""
        append(shown + more + "\n\n", if (result.isError) Style.ERROR else Style.RESULT)
      }

      override fun onContextTrimmed(tokens: Int) = later { append(DataBundle.message("agent.context.trimmed") + "\n", Style.TOOL) }

      override fun onStepLimit(steps: Int) = later { append(DataBundle.message("agent.step.limit", steps) + "\n\n", Style.ERROR) }
    }
    try {
      session.run(setup(), task, listener) { cancelled.get() }
    }
    catch (_: CancellationException) {
      later { append("\n" + DataBundle.message("agent.stopped") + "\n\n", Style.ERROR) }
    }
    catch (e: Exception) {
      later { append("\n" + (e.message ?: e.javaClass.simpleName) + "\n\n", Style.ERROR) }
    }
    finally {
      later {
        running = null
        send.isEnabled = true
        if (status.text == DataBundle.message("agent.status.working")) status.text = DataBundle.message("agent.status.ready")
      }
    }
  }

  /** The model, the tools and the limits from the current settings. It reads the API key, so call it on a pooled thread. */
  private fun setup(): AgentSetup {
    val context = AiSettings.agentContextTokens.coerceAtLeast(2_048)
    val answer = AiSettings.maxTokens.coerceAtMost(context / 4).coerceAtLeast(256)
    val endpoint = AiEndpoint(AiSettings.provider, AiSettings.effectiveBaseUrl, AiSettings.effectiveModel, AiSecrets.apiKey, answer)
    val root = Path.of(project.basePath ?: System.getProperty("user.home"))
    val data = if (AiSettings.agentDataTools) dataTools ?: McpService.newTools().also { dataTools = it } else null
    val host = AiSettings.agentSshHost
    val folder = AiSettings.agentSshFolder
    val tools = AgentTools(root, IdeAgentHost(project, autoAccept::get), { AiSettings.agentAllowedCommandList }, data, { host }, { folder })
    val extra = if (host.isEmpty()) "" else "Use run_remote for the commands on the server $host."
    val system = AgentSession.systemPrompt(root.toString(), System.getProperty("os.name"), extra)
    return AgentSetup(AgentChat(endpoint, reasoningEffort = AiSettings.agentReasoningEffort), tools, system, AiSettings.agentMaxSteps.coerceAtLeast(1), context, answer)
  }

  private fun summary(arguments: String): String {
    val json = AgentChat.parseArguments(arguments) ?: return arguments.take(120)
    val text = json.entrySet().joinToString(" ") { (name, value) ->
      val shown = if (value.isJsonPrimitive) value.asString else value.toString()
      "$name=" + shown.replace('\n', ' ').let { if (it.length > 80) it.take(80) + "…" else it }
    }
    return text.take(300)
  }

  private enum class Style { USER, ANSWER, TOOL, RESULT, ERROR }

  private fun append(text: String, style: Style) {
    val attributes = SimpleAttributeSet()
    when (style) {
      Style.USER -> StyleConstants.setBold(attributes, true)
      Style.ANSWER -> Unit
      Style.TOOL -> StyleConstants.setForeground(attributes, JBColor.BLUE)
      Style.RESULT -> {
        StyleConstants.setForeground(attributes, UIUtil.getContextHelpForeground())
        StyleConstants.setFontFamily(attributes, Font.MONOSPACED)
      }
      Style.ERROR -> StyleConstants.setForeground(attributes, JBColor.RED)
    }
    val document = transcript.styledDocument
    document.insertString(document.length, text, attributes)
    transcript.caretPosition = document.length
  }

  private fun later(block: () -> Unit) = ApplicationManager.getApplication().invokeLater(block, ModalityState.any())

  override fun dispose() {
    cancelled.set(true)
    dataTools?.close()
  }

  private companion object {
    const val RESULT_LINES = 4
  }
}

/** The IDE side of the agent tools: the dialogs, the editor documents and the commands. */
class IdeAgentHost(private val project: Project, private val autoAccept: () -> Boolean) : AgentHost {
  override fun approveEdit(path: Path, before: String?, after: String): Boolean {
    if (autoAccept()) return true
    var accepted = false
    ApplicationManager.getApplication().invokeAndWait({ accepted = AgentEditDialog(project, path, before, after).showAndGet() }, ModalityState.any())
    return accepted
  }

  override fun approveCommand(command: String): Boolean = ask(DataBundle.message("agent.command.message", command))

  override fun approveRemoteCommand(host: String, command: String): Boolean = ask(DataBundle.message("agent.command.message.ssh", command, host))

  private fun ask(message: String): Boolean {
    var accepted = false
    ApplicationManager.getApplication().invokeAndWait({
      accepted = Messages.showYesNoDialog(
        project, message, DataBundle.message("agent.command.title"),
        DataBundle.message("agent.command.run"), DataBundle.message("agent.command.cancel"), Messages.getQuestionIcon(),
      ) == Messages.YES
    }, ModalityState.any())
    return accepted
  }

  override fun readText(path: Path): String = runReadActionBlocking {
    val file = LocalFileSystem.getInstance().findFileByNioFile(path)
    file?.let { FileDocumentManager.getInstance().getCachedDocument(it)?.text } ?: Files.readString(path)
  }

  override fun writeText(path: Path, text: String) {
    ApplicationManager.getApplication().invokeAndWait({
      WriteCommandAction.runWriteCommandAction(project, DataBundle.message("agent.edit.command"), null, {
        val existing = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
        val file = existing ?: VfsUtil.createDirectoryIfMissing(path.parent.toString())!!.createChildData(this, path.name)
        val document = FileDocumentManager.getInstance().getDocument(file)
        if (document != null) document.setText(StringUtil.convertLineSeparators(text)) else VfsUtil.saveText(file, text)
        if (existing == null) OpenFileDescriptor(project, file).navigate(false)
      })
    }, ModalityState.any())
  }

  override fun run(command: String, directory: Path, timeoutSeconds: Long): CommandResult {
    ApplicationManager.getApplication().invokeAndWait({ FileDocumentManager.getInstance().saveAllDocuments() }, ModalityState.any())
    val result = AgentHost.runShell(command, directory, timeoutSeconds)
    LocalFileSystem.getInstance().findFileByNioFile(directory)?.let { VfsUtil.markDirtyAndRefresh(true, true, true, it) }
    return result
  }
}

/** Shows a change of the agent as a diff. OK applies the change. */
class AgentEditDialog(project: Project, path: Path, before: String?, after: String) : DialogWrapper(project) {
  private val diff = DiffManager.getInstance().createRequestPanel(project, disposable, null)

  init {
    title = DataBundle.message(if (before == null) "agent.edit.title.new" else "agent.edit.title", path.name)
    setOKButtonText(DataBundle.message("agent.edit.apply"))
    setCancelButtonText(DataBundle.message("agent.edit.reject"))
    val type = FileTypeManager.getInstance().getFileTypeByFileName(path.name)
    val factory = DiffContentFactory.getInstance()
    diff.setRequest(SimpleDiffRequest(
      path.toString(),
      factory.create(project, StringUtil.convertLineSeparators(before.orEmpty()), type),
      factory.create(project, StringUtil.convertLineSeparators(after), type),
      DataBundle.message("agent.edit.current"),
      DataBundle.message("agent.edit.proposed"),
    ))
    init()
  }

  override fun createCenterPanel(): JComponent = diff.component.apply { preferredSize = JBUI.size(900, 600) }

  override fun getDimensionServiceKey() = "ReStudio.AgentEditDialog"
}
