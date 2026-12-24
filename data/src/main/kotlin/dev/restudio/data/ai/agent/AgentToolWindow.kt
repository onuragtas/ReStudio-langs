package dev.restudio.data.ai.agent

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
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
class AgentPanel(private val project: Project) : JPanel(BorderLayout()), Disposable, com.intellij.openapi.actionSystem.UiDataProvider {
  private val transcript = JTextPane().apply {
    isEditable = false
    // Wrap a long path or command at any character, so a line never runs off the panel.
    editorKit = WrapEditorKit()
    border = JBUI.Borders.empty(8)
    getAccessibleContext().accessibleName = DataBundle.message("agent.transcript")
  }
  private val transcriptScroll = JBScrollPane(transcript)
  private val input = JBTextArea(3, 40).apply {
    lineWrap = true
    wrapStyleWord = true
    emptyText.text = DataBundle.message("agent.input.hint")
    getAccessibleContext().accessibleName = DataBundle.message("agent.input")
  }
  private val send = JButton(DataBundle.message("agent.send"))
  private val status = JBLabel().apply {
    foreground = UIUtil.getContextHelpForeground()
    border = JBUI.Borders.empty(2, 8)
  }
  private val session = AgentSession()
  private val cancelled = AtomicBoolean()
  private val mode = ComboBox(AgentMode.entries.toTypedArray()).apply {
    renderer = textListCellRenderer("") { it: AgentMode -> DataBundle.message("agent.mode." + it.name.lowercase()) }
    selectedItem = AiSettings.agentMode
    toolTipText = DataBundle.message("agent.mode.tooltip")
    getAccessibleContext().accessibleName = DataBundle.message("agent.mode")
    addActionListener { AiSettings.agentMode = selectedItem as AgentMode }
  }

  /** The files of the next message. */
  private val pending = mutableListOf<Path>()

  /** The selected code of the next message. */
  private val snippets = mutableListOf<AgentSnippet>()

  /** The saved chats of this project. */
  private val store = AgentChatStore(com.intellij.openapi.application.PathManager.getConfigDir().resolve("restudio-agent").resolve("chats").resolve(project.locationHash))
  private var chatId = newId()
  private var chatTitle = ""
  private var chatCreated = System.currentTimeMillis()

  /** True after "Allow in This Chat" for the internet. */
  private val webAllowed = AtomicBoolean()
  private val mcpAllowed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
  private val runAllowed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
  private var mcp: AgentMcp? = null
  private var mcpConfig = ""

  /** The transcript as parts, so the chat can be saved and shown again. Changed only on the EDT. */
  private val parts = mutableListOf<AgentTranscriptPart>()

  /** The truncated tool outputs of the chat that the user can still open. */
  private val collapses = mutableListOf<Collapsed>()

  /** A message that the user typed while a task was running. It starts after the task. */
  private class Queued(val text: String, val files: List<Path>, val snippets: List<AgentSnippet>)

  /** The messages that wait for the running task to end. */
  private val queued = java.util.ArrayDeque<Queued>()

  /** All files that the user attached in this chat. The tools can read them. */
  private val attached = java.util.concurrent.CopyOnWriteArraySet<Path>()
  private val chips = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 2)).apply { isVisible = false }

  @Volatile
  private var running: Future<*>? = null
  private var dataTools: McpTools? = null

  /** The usage of all chats on each day. */
  private val ledger = AgentLedger(com.intellij.openapi.application.PathManager.getConfigDir().resolve("restudio-agent").resolve("usage.json"))

  /** The usage of the chat that the ledger has. Changed only on the EDT. */
  private var ledgerMark = AgentUsageTotals()

  /** The text of each file before the first change of the agent in this chat. Null is a file that the agent made. */
  private val originals = java.util.Collections.synchronizedMap(LinkedHashMap<Path, String?>())

  /** The files that the agent changed in this chat, with their line counts. Changed only on the EDT. */
  private var files: List<AgentFileChange> = emptyList()

  private val sidebar = AgentSidebar({ id -> if (running == null) store.load(id)?.let(::open) }, ::showFileChange)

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
        override fun actionPerformed(e: AnActionEvent) {
          // The stop also drops the messages that waited, so they do not start after the stop.
          cancelled.set(true)
          queued.clear()
        }
        override fun update(e: AnActionEvent) {
          e.presentation.isEnabled = running != null
        }
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
      },
      object : DumbAwareAction(DataBundle.message("agent.history"), DataBundle.message("agent.history.description"), AllIcons.Vcs.History) {
        override fun actionPerformed(e: AnActionEvent) = showHistory(e)
        override fun update(e: AnActionEvent) {
          e.presentation.isEnabled = running == null
        }
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
      },
      object : DumbAwareAction(DataBundle.message("agent.delete"), null, AllIcons.Actions.GC) {
        override fun actionPerformed(e: AnActionEvent) = deleteChat()
        override fun update(e: AnActionEvent) {
          e.presentation.isEnabled = running == null && parts.isNotEmpty()
        }
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
      },
      object : com.intellij.openapi.project.DumbAwareToggleAction(DataBundle.message("agent.side.toggle"), null, AllIcons.Actions.PreviewDetails) {
        override fun isSelected(e: AnActionEvent) = sidebar.isVisible
        override fun setSelected(e: AnActionEvent, state: Boolean) {
          sidebar.isVisible = state
          com.intellij.ide.util.PropertiesComponent.getInstance().setValue(SIDEBAR_KEY, state, true)
          sidebar.parent?.revalidate()
        }
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
      },
      object : DumbAwareAction(DataBundle.message("ai.settings.open"), null, AllIcons.General.Settings) {
        override fun actionPerformed(e: AnActionEvent) = ShowSettingsUtil.getInstance().showSettingsDialog(project, AiConfigurable::class.java)
      },
    )
    val toolbar = ActionManager.getInstance().createActionToolbar("ReStudio.Agent", group, true)
    toolbar.targetComponent = this
    add(toolbar.component, BorderLayout.NORTH)
    val split = com.intellij.ui.OnePixelSplitter(false, "restudio.data.ai.agent.split", 0.72f).apply {
      firstComponent = transcriptScroll
      secondComponent = sidebar
    }
    sidebar.isVisible = com.intellij.ide.util.PropertiesComponent.getInstance().getBoolean(SIDEBAR_KEY, true)
    add(split, BorderLayout.CENTER)

    send.addActionListener { submit() }
    input.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "agent.send")
    input.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, KeyEvent.SHIFT_DOWN_MASK), "insert-break")
    input.actionMap.put("agent.send", object : AbstractAction() {
      override fun actionPerformed(e: ActionEvent?) = submit()
    })
    // "@" in the input opens a list of the project files. The chosen file becomes an attachment.
    input.document.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
      override fun textChanged(e: javax.swing.event.DocumentEvent) {
        if (e.type != javax.swing.event.DocumentEvent.EventType.INSERT || e.length != 1 || running != null) return
        val at = e.offset
        if (input.text.getOrNull(at) != '@') return
        ApplicationManager.getApplication().invokeLater({ showMentions(at) }, ModalityState.stateForComponent(input))
      }
    })
    val attach = JButton(AllIcons.Actions.AddFile).apply {
      preferredSize = JBUI.size(30, 26)
      toolTipText = DataBundle.message("agent.attach.description")
      getAccessibleContext().accessibleName = DataBundle.message("agent.attach")
      addActionListener { chooseFiles() }
    }
    val controls = JPanel(BorderLayout()).apply {
      add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 0)).apply {
        add(attach)
        add(JBLabel(DataBundle.message("agent.mode")))
        add(mode)
      }, BorderLayout.WEST)
      add(send, BorderLayout.EAST)
    }
    val bottom = JPanel(BorderLayout()).apply {
      add(JPanel(BorderLayout()).apply {
        add(status, BorderLayout.NORTH)
        add(chips, BorderLayout.SOUTH)
      }, BorderLayout.NORTH)
      add(JBScrollPane(input), BorderLayout.CENTER)
      add(controls, BorderLayout.SOUTH)
      border = JBUI.Borders.empty(4)
    }
    // A file that the user drops on the panel becomes an attachment. Text still drops into the input as text.
    val drop = FileDropHandler(input.transferHandler) { files -> files.forEach(::attach) }
    input.transferHandler = drop
    transcript.transferHandler = FileDropHandler(transcript.transferHandler) { files -> files.forEach(::attach) }
    add(bottom, BorderLayout.SOUTH)
    status.text = DataBundle.message("agent.status.ready")
    installLinks()
    store.list().firstOrNull()?.let(::open) ?: refreshSidebar()
  }

  /** A click on a file part opens the file. A click on an action part runs the action. */
  private fun installLinks() {
    val listener = object : java.awt.event.MouseAdapter() {
      private fun attributes(e: java.awt.event.MouseEvent): javax.swing.text.AttributeSet? {
        val offset = transcript.viewToModel2D(e.point)
        if (offset < 0) return null
        return transcript.styledDocument.getCharacterElement(offset).attributes
      }

      override fun mouseClicked(e: java.awt.event.MouseEvent) {
        val attributes = attributes(e) ?: return
        (attributes.getAttribute(ACTION) as? Runnable)?.let {
          it.run()
          return
        }
        (attributes.getAttribute(FILE) as? String)?.let(::openFile)
      }

      override fun mouseMoved(e: java.awt.event.MouseEvent) {
        val attributes = attributes(e)
        val link = attributes != null && (attributes.getAttribute(ACTION) != null || attributes.getAttribute(FILE) != null)
        transcript.cursor = java.awt.Cursor.getPredefinedCursor(if (link) java.awt.Cursor.HAND_CURSOR else java.awt.Cursor.TEXT_CURSOR)
      }
    }
    transcript.addMouseListener(listener)
    transcript.addMouseMotionListener(listener)
  }

  private fun openFile(path: String) {
    val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Path.of(path)) ?: return
    OpenFileDescriptor(project, file).navigate(true)
  }

  private fun showHistory(e: AnActionEvent) {
    val chats = store.list()
    if (chats.isEmpty()) {
      com.intellij.openapi.ui.popup.JBPopupFactory.getInstance()
        .createMessage(DataBundle.message("agent.history.empty")).showUnderneathOf(e.inputEvent?.component ?: this)
      return
    }
    val format = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
    com.intellij.openapi.ui.popup.JBPopupFactory.getInstance().createPopupChooserBuilder(chats)
      .setTitle(DataBundle.message("agent.history"))
      .setRenderer(textListCellRenderer("") { chat: AgentSavedChat ->
        (if (chat.id == chatId) "● " else "") + chat.title.ifEmpty { "…" } + "   " + format.format(java.util.Date(chat.updated)) +
        if (chat.usage.hasCost) "   " + AgentUsageTotals.money(chat.usage.cost) else ""
      })
      .setItemChosenCallback { chat -> if (chat.id != chatId) open(chat) }
      .setNamerForFiltering { it.title }
      .createPopup()
      .showUnderneathOf(e.inputEvent?.component ?: this)
  }

  private fun open(chat: AgentSavedChat) {
    clearView()
    chatId = chat.id
    chatTitle = chat.title
    chatCreated = chat.created
    session.restore(chat.messages)
    session.restoreUsage(chat.usage)
    ledgerMark = chat.usage
    files = chat.files
    attached.addAll(chat.attached.mapNotNull { runCatching { Path.of(it) }.getOrNull() })
    chat.transcript.forEach { part ->
      val style = runCatching { Style.valueOf(part.style) }.getOrDefault(Style.ANSWER)
      append(part.text, style, part.link)
    }
    showUsage()
  }

  private fun deleteChat() {
    store.delete(chatId)
    newChat()
  }

  private fun clearView() {
    flushLedger()
    originals.clear()
    files = emptyList()
    webAllowed.set(false)
    mcpAllowed.clear()
    runAllowed.clear()
    attached.clear()
    pending.clear()
    snippets.clear()
    showChips()
    session.clear()
    ledgerMark = AgentUsageTotals()
    collapses.clear()
    queued.clear()
    parts.clear()
    transcript.text = ""
    status.text = DataBundle.message("agent.status.ready")
  }

  /**
   * Shows the context, the tokens and the cost of the chat in the status line, as opencode does. The tooltip has the
   * details. Call it on the EDT.
   */
  private fun showUsage() {
    val limit = AiSettings.agentContextTokens
    val used = session.usedTokens
    val percent = if (limit > 0) used * 100 / limit else 0
    val context = DataBundle.message(if (session.countedTokens) "agent.usage.context" else "agent.usage.context.estimated",
                                     AgentUsageTotals.tokens(used.toLong()), AgentUsageTotals.tokens(limit.toLong()), percent)
    val totals = session.usage
    // The side panel shows the tokens, so the status line keeps only the context and the cost there.
    status.text = when {
      totals.requests == 0 -> context
      sidebar.isVisible -> if (totals.hasCost) "$context · ${AgentUsageTotals.money(totals.cost)}" else context
      else -> "$context · ${usageText(totals)}"
    }
    flushLedger()
    refreshSidebar()
    status.toolTipText = if (totals.requests == 0) null else DataBundle.message("agent.usage.tooltip", totals.requests, totals.input, totals.cachedInput,
                                                                                totals.cacheWrite, totals.output, totals.reasoning,
                                                                                if (totals.hasCost) AgentUsageTotals.money(totals.cost) else "-",
                                                                                if (totals.serviceCost > 0) AgentUsageTotals.money(totals.serviceCost) else "-",
                                                                                totals.unpriced)
  }

  /** The tokens and the cost of [totals] in one line. The cost is missing when no call has a price. */
  private fun usageText(totals: AgentUsageTotals): String {
    val tokens = DataBundle.message("agent.usage.tokens", AgentUsageTotals.tokens(totals.input), AgentUsageTotals.tokens(totals.output)) +
                 if (totals.cachedInput > 0) " " + DataBundle.message("agent.usage.cached", AgentUsageTotals.tokens(totals.cachedInput)) else ""
    return if (totals.hasCost) "$tokens · ${AgentUsageTotals.money(totals.cost)}" else tokens
  }

  /** Adds the usage since the last call to the ledger of all chats. Call it on the EDT. */
  private fun flushLedger() {
    val delta = session.usage.minus(ledgerMark)
    ledgerMark = session.usage
    if (delta.requests <= 0) return
    ApplicationManager.getApplication().executeOnPooledThread {
      runCatching { ledger.add(delta) }.onFailure { com.intellij.openapi.diagnostic.Logger.getInstance(AgentPanel::class.java).warn("Cannot save the agent usage", it) }
    }
  }

  /** Reads the sessions and the ledger on a pooled thread, then shows them in the side panel. Call it on the EDT. */
  private fun refreshSidebar() {
    if (!sidebar.isVisible) return
    val title = chatTitle
    val used = session.usedTokens
    val counted = session.countedTokens
    val chat = session.usage
    val changed = files
    val current = chatId
    ApplicationManager.getApplication().executeOnPooledThread {
      val chats = runCatching { store.list() }.getOrDefault(emptyList())
      val today = runCatching { ledger.day() }.getOrDefault(AgentUsageTotals())
      val month = runCatching { ledger.month() }.getOrDefault(AgentUsageTotals())
      val all = runCatching { ledger.total() }.getOrDefault(AgentUsageTotals())
      later {
        sidebar.show(AgentSidebarState(title, AiSettings.effectiveModel, used, AiSettings.agentContextTokens, counted, chat, today, month, all, changed, chats, current))
      }
    }
  }

  /** Counts the changed lines of each file of [originals] against the file now. Call it on a pooled thread. */
  private fun countChanges(): List<AgentFileChange> {
    val base = project.basePath?.let { "$it/" }.orEmpty()
    val counted = synchronized(originals) { LinkedHashMap(originals) }.map { (path, before) ->
      val after = runCatching { runReadActionBlocking {
        LocalFileSystem.getInstance().findFileByNioFile(path)?.let { file -> FileDocumentManager.getInstance().getDocument(file)?.text } ?: if (Files.exists(path)) Files.readString(path) else null
      } }.getOrNull()
      AgentFileChange.of(path.toString().removePrefix(base), before, after)
    }
    // The files of a restored chat have no text from before, so they keep their counts.
    val names = counted.map { it.path }.toSet()
    return files.filter { it.path !in names } + counted.filter { it.added + it.removed > 0 || it.created }
  }

  /** Shows the changes of the agent in [change] as a diff, or opens the file when the text from before is not known. */
  private fun showFileChange(change: AgentFileChange) {
    val path = Path.of(change.path).let { if (it.isAbsolute) it else Path.of(project.basePath ?: "").resolve(it) }
    val known = synchronized(originals) { originals.containsKey(path) }
    val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
    if (!known || file == null) {
      openFile(path.toString())
      return
    }
    val factory = com.intellij.diff.DiffContentFactory.getInstance()
    val before = factory.create(project, synchronized(originals) { originals[path] }.orEmpty(), file.fileType)
    val request = com.intellij.diff.requests.SimpleDiffRequest(change.path, before, factory.create(project, file),
                                                                 DataBundle.message("agent.side.diff.before"), DataBundle.message("agent.side.diff.now"))
    com.intellij.diff.DiffManager.getInstance().showDiff(project, request)
  }

  /** Saves the chat on a pooled thread. Call it on the EDT. */
  private fun save() {
    if (parts.isEmpty()) return
    val chat = AgentSavedChat(chatId, chatTitle, chatCreated, System.currentTimeMillis(), session.messages, parts.toList(), attached.map { it.toString() },
                              session.usage, files)
    ApplicationManager.getApplication().executeOnPooledThread {
      runCatching { store.save(chat) }.onFailure { com.intellij.openapi.diagnostic.Logger.getInstance(AgentPanel::class.java).warn("Cannot save the agent chat", it) }
      later { refreshSidebar() }
    }
  }

  /** Adds the selected code of [file] to the next message. [from] and [to] are line numbers from 1. */
  fun addSelection(file: Path, from: Int, to: Int, text: String) {
    snippets.add(AgentSnippet(file.toAbsolutePath().normalize(), from, to, text))
    showChips()
  }

  /** Adds a text that has no file, for example the output of a console, to the next message. [source] names it. */
  fun addText(source: String, text: String) {
    snippets.add(AgentSnippet(null, 0, 0, text, source))
    showChips()
  }

  /** Starts [task] at once. When a task runs, the text waits in the input. */
  fun start(task: String) {
    input.text = task
    if (running == null) submit()
  }

  fun focusInput() {
    input.requestFocusInWindow()
  }

  /** Cmd+V or Ctrl+V with copied files or a copied image attaches them. A paste of text goes into the input as before. */
  private val filePaste = object : com.intellij.ide.PasteProvider {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun isPastePossible(dataContext: com.intellij.openapi.actionSystem.DataContext) = clipboardHasAttachment()
    override fun isPasteEnabled(dataContext: com.intellij.openapi.actionSystem.DataContext) = isPastePossible(dataContext)
    override fun performPaste(dataContext: com.intellij.openapi.actionSystem.DataContext) {
      pasteFiles()
    }
  }

  override fun uiDataSnapshot(sink: com.intellij.openapi.actionSystem.DataSink) {
    if (clipboardHasAttachment()) sink[com.intellij.openapi.actionSystem.PlatformDataKeys.PASTE_PROVIDER] = filePaste
  }

  /** Attaches the copied files. Gives false when the clipboard has no files. */
  @org.jetbrains.annotations.VisibleForTesting
  fun pasteFiles(): Boolean {
    val files = clipboardFiles().ifEmpty { listOfNotNull(clipboardImage()) }
    files.forEach(::attach)
    return files.isNotEmpty()
  }

  /** True when the clipboard has files, or an image without text, for example a screenshot. */
  private fun clipboardHasAttachment(): Boolean {
    if (clipboardFiles().isNotEmpty()) return true
    val manager = com.intellij.openapi.ide.CopyPasteManager.getInstance()
    return manager.areDataFlavorsAvailable(java.awt.datatransfer.DataFlavor.imageFlavor) &&
           !manager.areDataFlavorsAvailable(java.awt.datatransfer.DataFlavor.stringFlavor)
  }

  /** A copied image, for example a screenshot, as a PNG file in the config folder. Null when the clipboard has no image. */
  private fun clipboardImage(): Path? {
    if (!clipboardHasAttachment()) return null
    val manager = com.intellij.openapi.ide.CopyPasteManager.getInstance()
    val image = manager.getContents<java.awt.Image>(java.awt.datatransfer.DataFlavor.imageFlavor) ?: return null
    return AgentImages.save(image, com.intellij.openapi.application.PathManager.getConfigDir().resolve("restudio-agent").resolve("images"))
  }

  @get:org.jetbrains.annotations.VisibleForTesting
  val pendingFiles: List<Path> get() = pending.toList()

  @get:org.jetbrains.annotations.VisibleForTesting
  val inputComponent: javax.swing.JComponent get() = input

  @get:org.jetbrains.annotations.VisibleForTesting
  val transcriptText: String get() = transcript.text

  /** The status line and its tooltip, for the tests. */
  val statusText: String get() = status.text
  val statusTooltip: String? get() = status.toolTipText
  internal val sidebarTexts: List<String> get() = sidebar.texts

  internal fun appendToolResultForTest(error: Boolean, text: String) =
    ApplicationManager.getApplication().invokeAndWait { appendToolResult(error, text) }

  /** Opens the first truncated tool output, as a click does. Gives false when there is none. */
  internal fun expandFirstForTest(): Boolean {
    var done = false
    ApplicationManager.getApplication().invokeAndWait { collapses.firstOrNull()?.let { expand(it); done = true } }
    return done
  }

  @get:org.jetbrains.annotations.VisibleForTesting
  val isRunning: Boolean get() = running != null

  val queuedCount: Int get() = queued.size

  @org.jetbrains.annotations.VisibleForTesting
  fun sendForTest(text: String) {
    input.text = text
    submit()
  }

  @org.jetbrains.annotations.VisibleForTesting
  fun retryForTest() = resume()

  /** Runs the last link with [text] in the conversation, like a click on it. */
  @org.jetbrains.annotations.TestOnly
  fun clickActionForTest(text: String) {
    val document = transcript.styledDocument
    val start = transcript.text.lastIndexOf(text)
    check(start >= 0) { "No link $text" }
    (document.getCharacterElement(start).attributes.getAttribute(ACTION) as Runnable).run()
  }

  private fun clipboardFiles(): List<Path> {
    val manager = com.intellij.openapi.ide.CopyPasteManager.getInstance()
    if (!manager.areDataFlavorsAvailable(java.awt.datatransfer.DataFlavor.javaFileListFlavor)) return emptyList()
    val files = manager.getContents<List<*>>(java.awt.datatransfer.DataFlavor.javaFileListFlavor) ?: return emptyList()
    return files.filterIsInstance<java.io.File>().map { it.toPath() }
  }

  private fun chooseFiles() {
    val descriptor = FileChooserDescriptor(true, true, false, false, false, true).withTitle(DataBundle.message("agent.attach"))
    FileChooser.chooseFiles(descriptor, project, null) { files -> files.forEach { attach(it.toNioPath()) } }
  }

  /** Shows the project files under the caret. The chosen file gets its path after the "@" and becomes an attachment. */
  private fun showMentions(at: Int) {
    if (input.text.getOrNull(at) != '@') return
    val base = project.basePath?.let { Path.of(it) } ?: return
    com.intellij.openapi.application.ReadAction.nonBlocking<List<String>> { AgentMentions.files(project, base) }
      .finishOnUiThread(ModalityState.stateForComponent(input)) { files ->
        if (files.isEmpty() || input.text.getOrNull(at) != '@') return@finishOnUiThread
        val popup = com.intellij.openapi.ui.popup.JBPopupFactory.getInstance().createPopupChooserBuilder(files)
          .setTitle(DataBundle.message("agent.mention.title"))
          .setNamerForFiltering { it }
          .setItemChosenCallback { relative ->
            if (input.text.getOrNull(at) == '@') {
              input.document.insertString(at + 1, "$relative ", null)
              input.caretPosition = (at + 2 + relative.length).coerceAtMost(input.document.length)
            }
            attach(base.resolve(relative))
            input.requestFocusInWindow()
          }
          .createPopup()
        val point = runCatching { input.modelToView2D(at) }.getOrNull()
        if (point == null) popup.showUnderneathOf(input)
        else popup.show(com.intellij.ui.awt.RelativePoint(input, java.awt.Point(point.x.toInt(), (point.y + point.height).toInt())))
      }
      .submit(com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService())
  }

  fun attach(path: Path) {
    val file = path.toAbsolutePath().normalize()
    if (file in pending) return
    pending.add(file)
    showChips()
  }

  private fun showChips() {
    chips.removeAll()
    for (file in pending) {
      val size = runCatching { if (java.nio.file.Files.isRegularFile(file)) " (" + AgentAttachments.readableSize(java.nio.file.Files.size(file)) + ")" else "" }.getOrDefault("")
      chips.add(JBLabel(file.fileName.toString() + size, AllIcons.FileTypes.Any_type, javax.swing.SwingConstants.LEFT).apply {
        toolTipText = file.toString()
      })
      chips.add(com.intellij.ui.components.ActionLink("×") {
        pending.remove(file)
        showChips()
      }.apply { toolTipText = DataBundle.message("agent.attach.remove") })
    }
    for (snippet in snippets.toList()) {
      chips.add(JBLabel(snippet.label, AllIcons.Actions.Selectall, javax.swing.SwingConstants.LEFT).apply {
        toolTipText = snippet.file?.toString() ?: snippet.source
      })
      chips.add(com.intellij.ui.components.ActionLink("×") {
        snippets.remove(snippet)
        showChips()
      }.apply { toolTipText = DataBundle.message("agent.attach.remove") })
    }
    chips.isVisible = pending.isNotEmpty() || snippets.isNotEmpty()
    chips.revalidate()
    chips.repaint()
  }

  private fun newChat() {
    clearView()
    chatId = newId()
    chatTitle = ""
    chatCreated = System.currentTimeMillis()
    refreshSidebar()
  }

  private fun submit() {
    val task = input.text.trim()
    if (task.isEmpty()) return
    if (AiSettings.provider !in AgentChat.SUPPORTED) {
      append(DataBundle.message("agent.provider.unsupported") + "\n\n", Style.ERROR)
      return
    }
    if (task == COMPACT_COMMAND) {
      if (running != null) return
      input.text = ""
      compact()
      return
    }
    input.text = ""
    val files = pending.toList()
    val selected = snippets.toList()
    pending.clear()
    snippets.clear()
    showChips()
    // A message that the user types while a task runs waits for it. It starts when the task ends.
    if (running != null) {
      queued.add(Queued(task, files, selected))
      append("⏳ " + DataBundle.message("agent.queued", task) + "\n\n", Style.TOOL)
      return
    }
    startTask(task, files, selected)
  }

  private fun startTask(task: String, files: List<Path>, selected: List<AgentSnippet>) {
    attached.addAll(files)
    if (chatTitle.isEmpty()) chatTitle = AgentChatStore.title(task)
    append(task + "\n", Style.USER)
    files.forEach { append("📎 $it\n", Style.TOOL) }
    selected.forEach { append("✂ ${it.file}:${it.from}-${it.to}\n", Style.TOOL, it.file.toString()) }
    append("\n", Style.USER)
    cancelled.set(false)
    status.text = DataBundle.message("agent.status.working")
    val message = AgentAttachments.message(AgentSnippet.message(task, selected), files, AiSettings.agentContextTokens)
    val label = runCatching { com.intellij.history.LocalHistory.getInstance().putSystemLabel(project, DataBundle.message("agent.label", chatTitle)) }.getOrNull()
    running = ApplicationManager.getApplication().executeOnPooledThread { runTask(message, label, AgentAttachments.images(files)) }
  }

  /** Starts the next message that waited for the task, if the user did not stop. Call it on the EDT. */
  private fun startQueued() {
    if (running != null) return
    val next = queued.pollFirst() ?: return
    startTask(next.text, next.files, next.snippets)
  }

  /** Puts the conversation into a summary with the model, so the next tasks use less context. */
  private fun compact() {
    if (running != null) return
    if (session.messages.none { it.role == AgentRole.ASSISTANT }) {
      append(DataBundle.message("agent.compact.empty") + "\n\n", Style.TOOL)
      return
    }
    cancelled.set(false)
    send.isEnabled = false
    status.text = DataBundle.message("agent.status.compact")
    append(COMPACT_COMMAND + "\n\n", Style.USER)
    running = ApplicationManager.getApplication().executeOnPooledThread {
      val listener = object : AgentListener {
        override fun onSummary(text: String) = later {
          append(DataBundle.message("agent.context.summary") + "\n", Style.TOOL)
          append(text.trim() + "\n\n", Style.RESULT)
        }
      }
      val error = try {
        session.compact(setup().setup, listener) { cancelled.get() }
        null
      }
      catch (e: Exception) {
        if (e is com.intellij.openapi.progress.ProcessCanceledException) throw e
        e.message ?: e.javaClass.simpleName
      }
      later {
        running = null
        send.isEnabled = true
        status.text = DataBundle.message("agent.status.ready")
        if (error != null) append(error + "\n\n", Style.ERROR)
        save()
      }
    }
  }

  /** Continues the conversation after an error, without a new message. */
  private fun resume() {
    if (running != null || session.messages.isEmpty()) return
    cancelled.set(false)
    send.isEnabled = false
    status.text = DataBundle.message("agent.status.working")
    val label = runCatching { com.intellij.history.LocalHistory.getInstance().putSystemLabel(project, DataBundle.message("agent.label", chatTitle)) }.getOrNull()
    running = ApplicationManager.getApplication().executeOnPooledThread { runTask(null, label) }
  }

  private fun runTask(task: String?, label: com.intellij.history.Label?, images: List<AgentImage> = emptyList()) {
    val setup = setup()
    val host = setup.host
    val listener = object : AgentListener {
      private var answerStarted = false
      private var thinking = false
      private var code = newCode()

      private val block = StringBuilder()

      private fun newCode() = TagSplitter(
        "```", "```",
        { later { append(it, Style.ANSWER) } },
        { block.append(it); later { append(it, Style.CODE) } },
        dropOpenLine = true,
        onClose = {
          val text = block.toString().removeSuffix("\n")
          block.setLength(0)
          if (text.isNotBlank()) later { appendCodeActions(text) }
        },
      )

      override fun onThinking(text: String) {
        val first = !thinking
        thinking = true
        later {
          if (first) {
            append(DataBundle.message("agent.thinking") + "\n", Style.THINKING_TITLE)
            status.text = DataBundle.message("agent.status.thinking")
          }
          append(text, Style.THINKING)
        }
      }

      override fun onText(text: String) {
        val afterThinking = thinking
        thinking = false
        answerStarted = true
        later {
          if (afterThinking) {
            append("\n\n", Style.THINKING)
            status.text = DataBundle.message("agent.status.working")
          }
        }
        code.accept(text)
      }

      override fun onAnswer(reply: AgentReply) {
        code.finish()
        code = newCode()
        if (answerStarted || thinking) later { append("\n\n", Style.ANSWER) }
        answerStarted = false
        thinking = false
        later {
          showUsage()
          save()
        }
      }

      override fun onToolCall(call: AgentToolCall) = later {
        append("▸ ", Style.TOOL)
        append(call.name, Style.TOOL_NAME)
        append(" " + summary(call.arguments) + "\n", Style.RESULT)
      }

      override fun onToolResult(call: AgentToolCall, result: AgentToolResult) = later { appendToolResult(result.isError, result.text) }

      override fun onContextTrimmed(tokens: Int) = later { append(DataBundle.message("agent.context.trimmed") + "\n", Style.TOOL) }

      override fun onSummary(text: String) = later {
        append(DataBundle.message("agent.context.summary") + "\n", Style.TOOL)
        append(text.trim() + "\n\n", Style.RESULT)
      }

      override fun onStepLimit(steps: Int) = later {
        append(DataBundle.message("agent.step.limit", steps) + " ", Style.ERROR)
        appendAction(DataBundle.message("agent.continue")) {
          if (running == null) {
            input.text = DataBundle.message("agent.continue.task")
            submit()
          }
        }
        append("\n\n", Style.ERROR)
      }
    }
    val start = session.usage
    try {
      session.run(setup.setup, task, listener, { cancelled.get() }, images)
    }
    catch (_: CancellationException) {
      later { append("\n" + DataBundle.message("agent.stopped") + "\n\n", Style.ERROR) }
    }
    catch (e: Exception) {
      later {
        append("\n" + (e.message ?: e.javaClass.simpleName) + " ", Style.ERROR)
        appendAction(DataBundle.message("agent.retry")) { resume() }
        append("\n\n", Style.ERROR)
      }
    }
    finally {
      val changes = host.changes()
      val spent = session.usage.minus(start)
      val counted = if (changes.isEmpty()) null else countChanges()
      later {
        counted?.let { files = it }
        if (spent.requests > 0) append(DataBundle.message("agent.usage.task", spent.requests, usageText(spent)) + "\n\n", Style.TOOL)
        if (changes.isNotEmpty()) showChanges(changes, label)
        save()
        running = null
        send.isEnabled = true
        if (status.text == DataBundle.message("agent.status.working")) status.text = DataBundle.message("agent.status.ready")
        startQueued()
      }
    }
  }

  /** The model, the tools and the limits from the current settings. It reads the API key, so call it on a pooled thread. */
  private fun setup(): PanelSetup {
    val context = AiSettings.agentContextTokens.coerceAtLeast(2_048)
    val answer = AiSettings.maxTokens.coerceAtMost(context / 4).coerceAtLeast(256)
    val endpoint = AiEndpoint(AiSettings.provider, AiSettings.effectiveBaseUrl, AiSettings.effectiveModel, AiSecrets.apiKey, answer)
    val root = Path.of(project.basePath ?: System.getProperty("user.home"))
    val data = if (AiSettings.agentDataTools) dataTools ?: McpService.newTools().also { dataTools = it } else null
    val host = AiSettings.agentSshHost
    val folder = AiSettings.agentSshFolder
    val plan = mode.item == AgentMode.PLAN
    val ideHost = IdeAgentHost(project, { mode.item }, { cancelled.get() }, webAllowed, mcpAllowed, runAllowed, originals) { output ->
      val line = output.lines().lastOrNull { it.isNotBlank() }?.trim() ?: return@IdeAgentHost
      later { if (running != null) status.text = DataBundle.message("agent.status.output", line.take(120)) }
    }
    val search = AiSettings.agentSearch
    val searxng = AiSettings.agentSearxngUrl
    val web = AgentWeb({ search }, { searxng })
    val tools = AgentTools(root, ideHost, { AiSettings.agentAllowedCommandList }, data, { host }, { folder }, { attached }, web, { plan }, mcp(root))
    val extra = listOf(
      if (host.isEmpty()) "" else "Use run_remote for the commands on the server $host.",
      AgentSession.userInstructions(AiSettings.agentInstructions),
      AgentSession.projectInstructions(root),
      if (plan) AgentSession.PLAN_RULES else "",
    ).filter { it.isNotBlank() }.joinToString("\n\n")
    val system = AgentSession.systemPrompt(root.toString(), System.getProperty("os.name"), extra, endpoint.model)
    val setup = AgentSetup(AgentChat(endpoint, reasoningEffort = AiSettings.agentReasoningEffort,
                                     frequencyPenalty = AiSettings.agentFrequencyPenaltyValue, presencePenalty = AiSettings.agentPresencePenaltyValue),
                           tools, system, AiSettings.agentMaxSteps.coerceAtLeast(1), context, answer,
                           AiSettings.agentPrices)
    return PanelSetup(setup, ideHost)
  }

  /**
   * The MCP servers of the settings. The panel keeps them running between the tasks and starts them again when the
   * settings change. A wrong setting shows an error in the transcript, and the agent works without the servers.
   */
  @Synchronized
  private fun mcp(root: Path): AgentMcp? {
    val config = AiSettings.agentMcpServers
    if (config == mcpConfig && mcp != null) return mcp
    mcp?.close()
    mcp = null
    mcpConfig = config
    val servers = try {
      AgentMcpConfig.parse(config)
    }
    catch (e: AgentMcpError) {
      later { append("⚠ ${e.message}\n", Style.ERROR) }
      return null
    }
    if (servers.isEmpty()) return null
    later { status.text = DataBundle.message("agent.status.mcp", servers.size) }
    return AgentMcp(servers, root).also { started ->
      started.tools()
      started.errors.forEach { error -> later { append("⚠ MCP $error\n", Style.ERROR) } }
      mcp = started
    }
  }

  private class PanelSetup(val setup: AgentSetup, val host: IdeAgentHost)

  /** Shows the changed files as links and a link that reverts them to the state before the task. */
  private fun showChanges(changes: Map<Path, Boolean>, label: com.intellij.history.Label?) {
    append(DataBundle.message("agent.changed.files") + "\n", Style.TOOL)
    for (path in changes.keys) {
      append("   ", Style.ANSWER)
      append(path.toString().removePrefix((project.basePath ?: "") + "/"), Style.FILE, path.toString())
      append(if (changes[path] == true) "\n" else " (" + DataBundle.message("agent.changed.new") + ")\n", Style.ANSWER)
    }
    if (label != null) {
      appendAction(DataBundle.message("agent.revert")) { revert(changes, label) }
      append("\n\n", Style.ANSWER)
    }
  }

  /** Adds "Copy" and "Insert" under a code block of the answer. */
  private fun appendCodeActions(code: String) {
    if (!transcript.text.endsWith("\n")) append("\n", Style.ANSWER)
    appendAction(DataBundle.message("agent.code.copy")) {
      com.intellij.openapi.ide.CopyPasteManager.getInstance().setContents(java.awt.datatransfer.StringSelection(code))
      status.text = DataBundle.message("agent.code.copied")
    }
    append("   ", Style.ANSWER)
    appendAction(DataBundle.message("agent.code.insert")) { insertCode(code) }
    append("\n", Style.ANSWER)
  }

  /** Puts [code] at the caret of the selected editor, in place of the selection. */
  private fun insertCode(code: String) {
    val editor = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).selectedTextEditor
    if (editor == null || !editor.document.isWritable) {
      status.text = DataBundle.message("agent.code.no.editor")
      return
    }
    WriteCommandAction.runWriteCommandAction(project, DataBundle.message("agent.code.insert"), null, {
      val caret = editor.caretModel.primaryCaret
      val start = if (caret.hasSelection()) caret.selectionStart else caret.offset
      val end = if (caret.hasSelection()) caret.selectionEnd else caret.offset
      editor.document.replaceString(start, end, StringUtil.convertLineSeparators(code))
      caret.removeSelection()
      caret.moveToOffset(start + StringUtil.convertLineSeparators(code).length)
    })
    com.intellij.openapi.wm.IdeFocusManager.getInstance(project).requestFocus(editor.contentComponent, true)
    status.text = DataBundle.message("agent.code.inserted")
  }

  private fun revert(changes: Map<Path, Boolean>, label: com.intellij.history.Label) {
    val answer = Messages.showYesNoDialog(project, DataBundle.message("agent.revert.message", changes.size), DataBundle.message("agent.revert"), Messages.getWarningIcon())
    if (answer != Messages.YES) return
    FileDocumentManager.getInstance().saveAllDocuments()
    val failed = mutableListOf<String>()
    for ((path, existed) in changes) {
      val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path) ?: continue
      try {
        if (existed) label.revert(project, file)
        else WriteCommandAction.runWriteCommandAction(project, DataBundle.message("agent.revert"), null, { file.delete(this) })
      }
      catch (e: Exception) {
        failed.add(path.toString() + ": " + (e.message ?: e.javaClass.simpleName))
      }
    }
    if (failed.isEmpty()) append(DataBundle.message("agent.reverted", changes.size) + "\n\n", Style.TOOL)
    else append(failed.joinToString("\n", postfix = "\n\n"), Style.ERROR)
    ApplicationManager.getApplication().executeOnPooledThread {
      val counted = countChanges()
      later {
        files = counted
        save()
      }
    }
  }

  private fun summary(arguments: String): String {
    val json = AgentChat.parseArguments(arguments) ?: return arguments.take(120)
    val text = json.entrySet().joinToString(" ") { (name, value) ->
      val shown = if (value.isJsonPrimitive) value.asString else value.toString()
      "$name=" + shown.replace('\n', ' ').let { if (it.length > 80) it.take(80) + "…" else it }
    }
    return text.take(300)
  }

  private enum class Style { USER, ANSWER, CODE, FILE, THINKING_TITLE, THINKING, TOOL, TOOL_NAME, RESULT, ERROR }

  /** A truncated tool output: its place in the document, the shown length and the full text. A click opens the full text. */
  private class Collapsed(var start: Int, val length: Int, val full: String, val error: Boolean)

  /**
   * Shows a tool output. A short output comes in full. A long output shows the first lines and a link that opens the
   * rest in place.
   */
  private fun appendToolResult(error: Boolean, text: String) {
    val lines = text.lines()
    val style = if (error) Style.ERROR else Style.RESULT
    if (lines.size <= RESULT_LINES) {
      append(lines.joinToString("\n") { "   $it" } + "\n\n", style)
      return
    }
    val start = transcript.styledDocument.length
    val shown = lines.take(RESULT_LINES).joinToString("\n") { "   " + it.take(RESULT_CHARS) }
    append(shown + "\n", style)
    val markerText = "   " + DataBundle.message("agent.more.lines", lines.size - RESULT_LINES)
    val full = lines.joinToString("\n") { "   $it" }
    val collapsed = Collapsed(start, shown.length + 1 + markerText.length, full, error)
    collapses.add(collapsed)
    val markerAttributes = SimpleAttributeSet().apply {
      StyleConstants.setForeground(this, JBUI.CurrentTheme.Link.Foreground.ENABLED)
      StyleConstants.setUnderline(this, true)
      addAttribute(ACTION, Runnable { expand(collapsed) })
    }
    val document = transcript.styledDocument
    document.insertString(document.length, markerText, markerAttributes)
    // The saved chat keeps the marker as plain text, so a reopened chat shows the short output without a dead link.
    record(markerText, Style.RESULT, null)
    append("\n\n", style)
  }

  /** Replaces the short output of [collapsed] with its full text, and moves the markers that come after it. */
  private fun expand(collapsed: Collapsed) {
    if (!collapses.remove(collapsed)) return
    val document = transcript.styledDocument
    document.remove(collapsed.start, collapsed.length)
    val attributes = SimpleAttributeSet()
    if (collapsed.error) {
      StyleConstants.setForeground(attributes, JBColor.RED)
    }
    else {
      StyleConstants.setForeground(attributes, UIUtil.getContextHelpForeground())
      StyleConstants.setFontFamily(attributes, Font.MONOSPACED)
    }
    document.insertString(collapsed.start, collapsed.full, attributes)
    val delta = collapsed.full.length - collapsed.length
    collapses.forEach { if (it.start > collapsed.start) it.start += delta }
  }

  /** Adds a link that runs [action]. The saved chat keeps it as plain text. */
  private fun appendAction(text: String, action: () -> Unit) {
    val attributes = SimpleAttributeSet()
    StyleConstants.setForeground(attributes, JBUI.CurrentTheme.Link.Foreground.ENABLED)
    StyleConstants.setUnderline(attributes, true)
    attributes.addAttribute(ACTION, Runnable(action))
    val document = transcript.styledDocument
    document.insertString(document.length, text, attributes)
    record(text, Style.TOOL, null)
  }

  private fun record(text: String, style: Style, link: String?) {
    val last = parts.lastOrNull()
    if (link == null && last != null && last.link == null && last.style == style.name) parts[parts.size - 1] = last.copy(text = last.text + text)
    else parts.add(AgentTranscriptPart(style.name, text, link))
  }

  private fun append(text: String, style: Style, link: String? = null) {
    record(text, style, link)
    val attributes = SimpleAttributeSet()
    if (link != null) attributes.addAttribute(FILE, link)
    when (style) {
      Style.USER -> StyleConstants.setBold(attributes, true)
      Style.ANSWER -> Unit
      Style.CODE -> {
        StyleConstants.setFontFamily(attributes, Font.MONOSPACED)
        StyleConstants.setBackground(attributes, CODE_BACKGROUND)
      }
      Style.FILE -> {
        StyleConstants.setForeground(attributes, JBUI.CurrentTheme.Link.Foreground.ENABLED)
        StyleConstants.setUnderline(attributes, true)
      }
      Style.THINKING_TITLE -> {
        StyleConstants.setBold(attributes, true)
        StyleConstants.setForeground(attributes, THINKING_COLOR)
      }
      Style.THINKING -> {
        StyleConstants.setItalic(attributes, true)
        StyleConstants.setForeground(attributes, THINKING_COLOR)
        StyleConstants.setLeftIndent(attributes, JBUI.scale(12).toFloat())
      }
      Style.TOOL -> StyleConstants.setForeground(attributes, JBColor.BLUE)
      Style.TOOL_NAME -> {
        StyleConstants.setBold(attributes, true)
        StyleConstants.setForeground(attributes, JBColor.BLUE)
      }
      Style.RESULT -> {
        StyleConstants.setForeground(attributes, UIUtil.getContextHelpForeground())
        StyleConstants.setFontFamily(attributes, Font.MONOSPACED)
      }
      Style.ERROR -> StyleConstants.setForeground(attributes, JBColor.RED)
    }
    val document = transcript.styledDocument
    // Follow the output only when the view is at the bottom. A user who scrolls up to read stays there.
    val bar = transcriptScroll.verticalScrollBar
    val atBottom = atBottom(bar.value, bar.visibleAmount, bar.maximum, JBUI.scale(AUTOSCROLL_SLACK))
    document.insertString(document.length, text, attributes)
    if (atBottom) transcript.caretPosition = document.length
  }

  private fun later(block: () -> Unit) = ApplicationManager.getApplication().invokeLater(block, ModalityState.any())

  override fun dispose() {
    cancelled.set(true)
    dataTools?.close()
    synchronized(this) { mcp?.close() }
  }

  private companion object {
    const val COMPACT_COMMAND = "/compact"
    const val SIDEBAR_KEY = "restudio.data.ai.agent.sidebar"
    const val RESULT_LINES = 4
    const val RESULT_CHARS = 200

    /** The view counts as "at the bottom" within this many pixels, so autoscroll follows the output. */
    const val AUTOSCROLL_SLACK = 24
    val THINKING_COLOR = JBColor(java.awt.Color(0x8A, 0x5C, 0xC0), java.awt.Color(0xB0, 0x8C, 0xE0))
    val CODE_BACKGROUND = JBColor(java.awt.Color(0xF2, 0xF3, 0xF5), java.awt.Color(0x2B, 0x2D, 0x30))

    /** The attribute of a transcript part that opens a file. */
    const val FILE = "restudio.agent.file"

    /** The attribute of a transcript part that runs an action. */
    const val ACTION = "restudio.agent.action"

    fun newId(): String = java.util.UUID.randomUUID().toString()
  }
}

/** The IDE side of the agent tools: the dialogs, the editor documents and the commands. */
class IdeAgentHost(
  private val project: Project,
  private val mode: () -> AgentMode,
  private val cancelled: () -> Boolean = { false },
  private val webAllowed: AtomicBoolean = AtomicBoolean(),
  private val mcpAllowed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet(),
  /** The run configurations that the user allowed for the chat. */
  private val runAllowed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet(),
  /** The text of each file before the first change of the chat. Null is a new file. */
  private val originals: MutableMap<Path, String?> = java.util.Collections.synchronizedMap(LinkedHashMap()),
  private val progress: (String) -> Unit = {},
) : AgentHost {
  override fun onCommandOutput(text: String) = progress(text)

  /** The files that the task changed. The value is true when the file existed before the task. */
  private val changed = java.util.Collections.synchronizedMap(LinkedHashMap<Path, Boolean>())

  fun changes(): Map<Path, Boolean> = synchronized(changed) { LinkedHashMap(changed) }

  override fun isCancelled(): Boolean = cancelled()

  override fun approveEdit(path: Path, before: String?, after: String): Boolean {
    if (mode() == AgentMode.AUTO_EDIT || mode() == AgentMode.FULL_AUTO) return true
    var accepted = false
    ApplicationManager.getApplication().invokeAndWait({ accepted = AgentEditDialog(project, path, before, after).showAndGet() }, ModalityState.any())
    return accepted
  }

  override fun approveCommand(command: String): Boolean =
    mode() == AgentMode.FULL_AUTO || ask(DataBundle.message("agent.command.message", command), command)

  override fun approveRemoteCommand(host: String, command: String): Boolean =
    mode() == AgentMode.FULL_AUTO || ask(DataBundle.message("agent.command.message.ssh", command, host), command)

  override fun approveMcp(server: String, tool: String, arguments: String): Boolean {
    if (mode() == AgentMode.FULL_AUTO || "$server/$tool" in mcpAllowed) return true
    var accepted = false
    ApplicationManager.getApplication().invokeAndWait({
      val buttons = arrayOf(DataBundle.message("agent.command.run"), DataBundle.message("agent.mcp.allow.chat"), DataBundle.message("agent.command.cancel"))
      val choice = Messages.showDialog(project, DataBundle.message("agent.mcp.message", tool, server, arguments.take(600)),
                                       DataBundle.message("agent.mcp.title"), buttons, 0, Messages.getQuestionIcon())
      accepted = choice == 0 || choice == 1
      if (choice == 1) mcpAllowed.add("$server/$tool")
    }, ModalityState.defaultModalityState())
    return accepted
  }

  override fun approveWeb(what: String): Boolean {
    if (mode() == AgentMode.FULL_AUTO || webAllowed.get()) return true
    var accepted = false
    ApplicationManager.getApplication().invokeAndWait({
      val buttons = arrayOf(DataBundle.message("agent.web.allow"), DataBundle.message("agent.web.allow.chat"), DataBundle.message("agent.web.deny"))
      val choice = Messages.showDialog(project, DataBundle.message("agent.web.message", what), DataBundle.message("agent.web.title"), buttons, 0, Messages.getQuestionIcon())
      accepted = choice == 0 || choice == 1
      if (choice == 1) webAllowed.set(true)
    }, ModalityState.defaultModalityState())
    return accepted
  }

  /** Asks for a command. "Always allow" adds the command to the trusted commands, so it runs without a question next time. */
  private fun ask(message: String, command: String): Boolean {
    var accepted = false
    val canTrust = AgentTools.isAllowed(command, listOf(command))
    ApplicationManager.getApplication().invokeAndWait({
      val buttons = if (canTrust) arrayOf(DataBundle.message("agent.command.run"), DataBundle.message("agent.command.always"), DataBundle.message("agent.command.cancel"))
      else arrayOf(DataBundle.message("agent.command.run"), DataBundle.message("agent.command.cancel"))
      val choice = Messages.showDialog(project, message, DataBundle.message("agent.command.title"), buttons, 0, Messages.getQuestionIcon())
      accepted = choice == 0 || (canTrust && choice == 1)
      if (canTrust && choice == 1) AiSettings.agentAllowedCommands = (AiSettings.agentAllowedCommandList + command).distinct().joinToString("\n")
    }, ModalityState.any())
    return accepted
  }

  override fun readText(path: Path): String = runReadActionBlocking {
    val file = LocalFileSystem.getInstance().findFileByNioFile(path)
    file?.let { FileDocumentManager.getInstance().getCachedDocument(it)?.text } ?: Files.readString(path)
  }

  override fun writeText(path: Path, text: String) {
    synchronized(changed) { if (path !in changed) changed[path] = Files.exists(path) }
    synchronized(originals) { if (!originals.containsKey(path)) originals[path] = if (Files.exists(path)) runCatching { readText(path) }.getOrNull() else null }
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

  override fun findSymbols(query: String): List<AgentSymbol> = AgentSymbols.find(project, query)

  override fun runConfigurations(): List<AgentRunConfiguration> = AgentRunConfigurations.list(project)

  override fun approveRunConfiguration(name: String): Boolean {
    if (mode() == AgentMode.FULL_AUTO || name in runAllowed) return true
    var accepted = false
    ApplicationManager.getApplication().invokeAndWait({
      val buttons = arrayOf(DataBundle.message("agent.command.run"), DataBundle.message("agent.run.allow.chat"), DataBundle.message("agent.command.cancel"))
      val choice = Messages.showDialog(project, DataBundle.message("agent.run.message", name), DataBundle.message("agent.run.title"), buttons, 0, Messages.getQuestionIcon())
      accepted = choice == 0 || choice == 1
      if (choice == 1) runAllowed.add(name)
    }, ModalityState.defaultModalityState())
    return accepted
  }

  override fun runConfiguration(name: String, timeoutSeconds: Long): AgentRunResult =
    AgentRunConfigurations.run(project, name, timeoutSeconds, cancelled, progress)

  override fun findUsages(query: String): AgentUsages = AgentSymbols.usages(project, query)

  override fun changes(folder: Path): String? {
    if (!com.intellij.openapi.vcs.ProjectLevelVcsManager.getInstance(project).hasActiveVcss()) return null
    // The agent can have changed files a moment ago, so the change list must see the saved files first.
    ApplicationManager.getApplication().invokeAndWait({ FileDocumentManager.getInstance().saveAllDocuments() }, ModalityState.defaultModalityState())
    LocalFileSystem.getInstance().findFileByNioFile(folder)?.let { VfsUtil.markDirtyAndRefresh(false, true, true, it) }
    com.intellij.openapi.vcs.changes.VcsDirtyScopeManager.getInstance(project).markEverythingDirty()
    com.intellij.openapi.vcs.changes.ChangeListManagerEx.getInstanceEx(project).waitForUpdate()
    val root = project.basePath?.let { Path.of(it) }?.takeIf { folder.startsWith(it) } ?: folder
    return dev.restudio.data.ai.VcsChanges.diff(project, root, dev.restudio.data.ai.VcsChanges.changes(project, folder),
      dev.restudio.data.ai.VcsChanges.unversioned(project, folder), MAX_CHANGES_CHARS)
  }

  override fun rename(name: String, file: Path?, newName: String): String {
    class Target(val element: com.intellij.psi.SmartPsiElementPointer<com.intellij.psi.PsiElement>, val symbol: AgentSymbol, val files: Set<Path>)
    val found = com.intellij.openapi.application.ReadAction.nonBlocking<List<Target>> {
      AgentSymbols.renameTargets(project, name, file).map { (symbol, element) ->
        val files = LinkedHashSet<Path>()
        files.add(symbol.path)
        com.intellij.psi.search.searches.ReferencesSearch.search(element, com.intellij.psi.search.GlobalSearchScope.projectScope(project)).forEach(com.intellij.util.Processor { reference ->
          reference.element.containingFile?.virtualFile?.let { runCatching { it.toNioPath() }.getOrNull() }?.let(files::add)
          files.size < 1_000
        })
        Target(com.intellij.psi.SmartPointerManager.createPointer(element), symbol, files)
      }
    }.inSmartMode(project).executeSynchronously()
    val base = Path.of(project.basePath ?: "")
    if (found.isEmpty()) return "No declaration with exactly the name $name. Use find_symbol to see the names."
    if (found.size > 1) return "More declarations have the name $name. Give the path of one:\n" + AgentSymbols.format(found.map { it.symbol }, base)
    val target = found.single()
    if (mode() != AgentMode.AUTO_EDIT && mode() != AgentMode.FULL_AUTO) {
      var accepted = false
      ApplicationManager.getApplication().invokeAndWait({
        accepted = Messages.showYesNoDialog(project, DataBundle.message("agent.rename.message", name, newName, target.files.size),
                                            DataBundle.message("agent.rename.title"), Messages.getQuestionIcon()) == Messages.YES
      }, ModalityState.defaultModalityState())
      if (!accepted) return AgentTools.REJECTED
    }
    synchronized(changed) { target.files.forEach { if (it !in changed) changed[it] = true } }
    var error: String? = null
    ApplicationManager.getApplication().invokeAndWait({
      val element = target.element.element
      if (element == null) {
        error = "The declaration is gone. Use find_symbol again."
        return@invokeAndWait
      }
      try {
        val rename = com.intellij.refactoring.RefactoringFactory.getInstance(project).createRename(element, newName, false, false)
        rename.isPreviewUsages = false
        rename.run()
        // The rename changes many files. The save puts them on the disk, so commands and git see the change.
        FileDocumentManager.getInstance().saveAllDocuments()
      }
      catch (e: Exception) {
        if (e is com.intellij.openapi.progress.ProcessCanceledException) throw e
        error = e.message ?: e.javaClass.simpleName
      }
    }, ModalityState.defaultModalityState())
    error?.let { return "Error: the rename failed: $it" }
    val shown = target.files.joinToString("\n") { path -> base.relativize(path).toString().takeIf { path.startsWith(base) } ?: path.toString() }
    return "Renamed $name to $newName in ${target.files.size} files:\n$shown"
  }

  /** Runs the highlighting passes of the IDE on the file, like the code analysis before a commit. */
  override fun problems(path: Path, warnings: Boolean): List<AgentProblem>? {
    val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path) ?: return null
    ApplicationManager.getApplication().invokeAndWait({
      com.intellij.psi.PsiDocumentManager.getInstance(project).commitAllDocuments()
    }, ModalityState.defaultModalityState())
    val minimum = if (warnings) com.intellij.lang.annotation.HighlightSeverity.WARNING else com.intellij.lang.annotation.HighlightSeverity.ERROR
    val runner = com.intellij.codeInsight.daemon.impl.MainPassesRunner(project, DataBundle.message("agent.problems.progress"), null)
    val indicator = com.intellij.openapi.progress.util.ProgressIndicatorBase()
    val infos = com.intellij.openapi.progress.ProgressManager.getInstance().runProcess<Map<com.intellij.openapi.editor.Document, List<com.intellij.codeInsight.daemon.impl.HighlightInfo>>>(
      { runner.runMainPasses(listOf(file), minimum) }, indicator)
    return runReadActionBlocking {
      infos.flatMap { (document, list) ->
        list.filter { it.severity >= minimum && !it.description.isNullOrBlank() }.map { info ->
          val line = document.getLineNumber(info.startOffset.coerceIn(0, document.textLength)) + 1
          AgentProblem(line, if (info.severity >= com.intellij.lang.annotation.HighlightSeverity.ERROR) "ERROR" else "WARNING", StringUtil.removeHtmlTags(info.description, true))
        }
      }.distinct()
    }
  }

  override fun run(command: String, directory: Path, timeoutSeconds: Long): CommandResult {
    ApplicationManager.getApplication().invokeAndWait({ FileDocumentManager.getInstance().saveAllDocuments() }, ModalityState.defaultModalityState())
    val result = AgentHost.runShell(command, directory, timeoutSeconds, cancelled, progress)
    LocalFileSystem.getInstance().findFileByNioFile(directory)?.let { VfsUtil.markDirtyAndRefresh(true, true, true, it) }
    return result
  }

  private companion object {
    /** The most characters of the diff that get_changes gives. */
    const val MAX_CHANGES_CHARS = 30_000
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

/** How much the agent does without a question. */
enum class AgentMode { PLAN, ASK, AUTO_EDIT, FULL_AUTO }

/** Takes the dropped files and gives the other drops, such as text, to [delegate]. */
private class FileDropHandler(private val delegate: javax.swing.TransferHandler?, private val onFiles: (List<Path>) -> Unit) : javax.swing.TransferHandler() {
  override fun canImport(support: TransferSupport): Boolean =
    support.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.javaFileListFlavor) || delegate?.canImport(support) == true

  override fun importData(support: TransferSupport): Boolean {
    if (support.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.javaFileListFlavor)) {
      val files = runCatching { support.transferable.getTransferData(java.awt.datatransfer.DataFlavor.javaFileListFlavor) as List<*> }.getOrNull() ?: return false
      onFiles(files.filterIsInstance<java.io.File>().map { it.toPath() })
      return true
    }
    return delegate?.importData(support) == true
  }

  override fun getSourceActions(c: JComponent): Int = delegate?.getSourceActions(c) ?: NONE

  override fun exportToClipboard(comp: JComponent, clip: java.awt.datatransfer.Clipboard, action: Int) {
    delegate?.exportToClipboard(comp, clip, action)
  }
}

/** Selected code that the user sends with the next task. [from] and [to] are line numbers from 1. */
/** A code selection of [file], or a text from [source] when the text has no file. */
data class AgentSnippet(val file: Path?, val from: Int, val to: Int, val text: String, val source: String? = null) {
  /** The text of the chip above the input. */
  val label: String get() = if (file != null) "${file.fileName}:$from-$to" else source.orEmpty()

  companion object {
    fun message(task: String, snippets: List<AgentSnippet>): String {
      if (snippets.isEmpty()) return task
      return task.trim() + "\n\n" + snippets.joinToString("\n\n") {
        if (it.file != null) "Selected code from ${it.file}, lines ${it.from}-${it.to}:\n```\n${it.text}\n```"
        else "Text from ${it.source}:\n```\n${it.text}\n```"
      }
    }
  }
}
