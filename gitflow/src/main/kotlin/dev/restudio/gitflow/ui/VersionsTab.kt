package dev.restudio.gitflow.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.vcs.changes.ui.ChangesViewContentProvider
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBList
import com.intellij.ui.content.Content
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.ui.table.JBTable
import com.intellij.util.text.DateFormatUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.components.BorderLayoutPanel
import dev.restudio.gitflow.Branches
import dev.restudio.gitflow.FlowCommit
import dev.restudio.gitflow.FlowConfig
import dev.restudio.gitflow.FlowException
import dev.restudio.gitflow.GitflowBundle
import dev.restudio.gitflow.History
import dev.restudio.gitflow.HistoryEntry
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryChangeListener
import git4idea.repo.GitRepositoryManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.util.function.Predicate
import java.util.function.Supplier
import javax.swing.DefaultComboBoxModel
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent
import javax.swing.table.AbstractTableModel

/** The tab "Versions" of the Git tool window. */
class VersionsTab(private val project: Project) : ChangesViewContentProvider {
  override fun initTabContent(content: Content) {
    val panel = VersionsPanel(project)
    content.component = panel
    content.setDisposer(panel)
  }

  /** The tab is only for a project with a Git repository. */
  class Visibility : Predicate<Project> {
    override fun test(project: Project): Boolean = GitRepositoryManager.getInstance(project).repositories.isNotEmpty()
  }

  class Title : Supplier<String> {
    override fun get(): String = GitflowBundle.message("tab.versions")
  }

  companion object {
    /** The ID in plugin.xml. */
    const val NAME: String = "Versions"
  }
}

/** The steps of the production branch, with the undo and the redo of each one. */
class VersionsPanel(private val project: Project) : SimpleToolWindowPanel(false, true), Disposable {
  private val runner = FlowRunner.getInstance(project)
  private val model = Model()
  private val table = JBTable(model)
  private val commits = JBList<FlowCommit>()
  private val search = SearchTextField(false)
  private val repositoryBox = ComboBox<GitRepository>()
  private var history: History? = null
  private var job: Job? = null
  private var isDisposed = false

  private val repository: GitRepository? get() = repositoryBox.selectedItem as? GitRepository

  init {
    table.setShowGrid(false)
    table.selectionModel.selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION
    table.setDefaultRenderer(Any::class.java, EntryRenderer())
    for ((column, width) in listOf(360, 120, 130, 130, 120).withIndex()) table.columnModel.getColumn(column).preferredWidth = JBUI.scale(width)
    table.selectionModel.addListSelectionListener { showCommits() }
    table.accessibleContext.accessibleName = GitflowBundle.message("tab.versions")
    commits.cellRenderer = textListCellRenderer("") { "${it.subject}  —  ${it.author}, ${DateFormatUtil.formatDate(it.date.toEpochMilli())}" }
    commits.emptyText.text = GitflowBundle.message("commits.none")
    repositoryBox.renderer = textListCellRenderer("") { it.root.name }
    search.textEditor.emptyText.text = GitflowBundle.message("search.hint")
    search.addDocumentListener(object : DocumentAdapter() {
      override fun textChanged(e: DocumentEvent) = filter()
    })

    val actions = ActionManager.getInstance()
    val changeActions = listOf(Undo(), Redo(), GoBack(), Compare())
    val toolbar = actions.createActionToolbar("ReStudio.Gitflow.Versions", DefaultActionGroup().apply {
      add(Refresh())
      addSeparator()
      add(actions.getAction("ReStudio.Gitflow.StartHotfix"))
      add(actions.getAction("ReStudio.Gitflow.FinishHotfix"))
      addSeparator()
      changeActions.forEach(::add)
      add(actions.getAction("ReStudio.Gitflow.UndoTasks"))
    }, false)
    toolbar.targetComponent = this
    setToolbar(toolbar.component)
    PopupHandler.installPopupMenu(table, DefaultActionGroup(changeActions), "ReStudio.Gitflow.VersionsPopup")

    val top = BorderLayoutPanel().addToCenter(search).addToLeft(repositoryBox)
    val splitter = OnePixelSplitter(false, "ReStudio.Gitflow.Versions", 0.65f)
    splitter.firstComponent = BorderLayoutPanel().addToTop(top).addToCenter(ScrollPaneFactory.createScrollPane(table, true))
    splitter.secondComponent = ScrollPaneFactory.createScrollPane(commits, true)
    setContent(splitter)

    fillRepositories()
    repositoryBox.addActionListener { reload() }
    project.messageBus.connect(this).subscribe(GitRepository.GIT_REPO_CHANGE, GitRepositoryChangeListener {
      runner.scope.launch(Dispatchers.EDT) {
        if (isDisposed) return@launch
        fillRepositories()
        reload()
      }
    })
    reload()
  }

  private fun fillRepositories() {
    val all = GitRepositoryManager.getInstance(project).repositories
    if (List(repositoryBox.itemCount) { repositoryBox.getItemAt(it) } == all) return
    val before = repository
    repositoryBox.model = DefaultComboBoxModel(all.toTypedArray())
    if (before in all) repositoryBox.selectedItem = before
    repositoryBox.isVisible = all.size > 1
  }

  /** Reads the history again. With [fetch], the commits of the remote come first. */
  private fun reload(fetch: Boolean = false) {
    val repository = repository ?: return
    job?.cancel()
    table.setPaintBusy(true)
    job = runner.scope.launch {
      val git = IdeGit(repository)
      val result = runCatching {
        runInterruptible(Dispatchers.IO) {
          val config = FlowConfig.load(git) ?: throw FlowException(GitflowBundle.message("error.no.production"))
          if (fetch) Branches(git, config).fetch()
          History.load(git, config)
        }
      }
      withContext(Dispatchers.EDT) {
        val error = result.exceptionOrNull()
        if (error is CancellationException || isDisposed) return@withContext
        table.setPaintBusy(false)
        // A failed fetch keeps the list that the user has.
        if (error == null || !fetch) history = result.getOrNull()
        table.emptyText.text = error?.message ?: GitflowBundle.message("versions.none")
        if (error != null && fetch) runner.notify(error.message.orEmpty(), com.intellij.notification.NotificationType.ERROR)
        filter()
      }
    }
  }

  private fun filter() {
    val selected = selection().mapTo(HashSet()) { it.commit.hash }
    val words = search.text.trim().split(' ').filter { it.isNotEmpty() }
    model.entries = history?.entries.orEmpty().filter { entry ->
      words.all { word -> texts(entry).any { it.contains(word, ignoreCase = true) } }
    }
    for ((index, entry) in model.entries.withIndex()) {
      if (entry.commit.hash in selected) table.selectionModel.addSelectionInterval(index, index)
    }
    showCommits()
  }

  private fun texts(entry: HistoryEntry): List<String> =
    entry.tags + entry.commit.subject + entry.commit.author + entry.tasks + entry.commits.flatMap { listOf(it.subject, it.author) } + entry.commit.hash

  private fun selection(): List<HistoryEntry> = table.selectedRows.toList().mapNotNull { model.entries.getOrNull(it) }

  private fun showCommits() {
    commits.setListData(selection().flatMap { it.ownCommits.ifEmpty { listOf(it.commit) } }.toTypedArray())
  }

  override fun dispose() {
    isDisposed = true
    job?.cancel()
  }

  private fun state(entry: HistoryEntry): String = when {
    entry.isUndone -> GitflowBundle.message("state.undone")
    entry === history?.entries?.firstOrNull { it.isVersion } -> GitflowBundle.message("state.last")
    entry.isVersion -> ""
    entry.deliveredIn == null -> GitflowBundle.message("state.no.version")
    else -> GitflowBundle.message("state.delivered", entry.deliveredIn!!)
  }

  private inner class Model : AbstractTableModel() {
    var entries: List<HistoryEntry> = emptyList()
      set(value) {
        field = value
        fireTableDataChanged()
      }

    override fun getRowCount() = entries.size
    override fun getColumnCount() = 5
    override fun getColumnName(column: Int): String = GitflowBundle.message(listOf("column.version", "column.tasks", "column.author", "column.date", "column.state")[column])
    override fun getValueAt(row: Int, column: Int): Any {
      val entry = entries[row]
      return when (column) {
        0 -> entry.title
        1 -> entry.tasks.joinToString()
        2 -> entry.commit.author
        3 -> DateFormatUtil.formatDateTime(entry.commit.date.toEpochMilli())
        else -> state(entry)
      }
    }
  }

  private inner class EntryRenderer : ColoredTableCellRenderer() {
    override fun customizeCellRenderer(table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int) {
      val entry = model.entries.getOrNull(row) ?: return
      val attributes = when {
        entry.isUndone && column == 0 -> SimpleTextAttributes(SimpleTextAttributes.STYLE_STRIKEOUT, null)
        entry.isVersion && column == 0 -> SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES
        else -> SimpleTextAttributes.REGULAR_ATTRIBUTES
      }
      if (column == 0) icon = if (entry.isVersion) AllIcons.Vcs.CommitNode else AllIcons.Vcs.Merge
      append(value?.toString().orEmpty(), attributes)
      if (column == 0 && entry.isVersion) {
        entry.ownCommits.lastOrNull()?.let { append("  ${it.subject}", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
      }
    }
  }

  /** An action on the selected rows. */
  private abstract inner class EntryAction(key: String, icon: javax.swing.Icon) :
    DumbAwareAction(GitflowBundle.message("action.$key"), GitflowBundle.message("action.$key.description"), icon) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
      val entries = selection()
      e.presentation.isEnabled = !runner.isBusy && history != null && entries.isNotEmpty() && isPossible(entries)
    }

    override fun actionPerformed(e: AnActionEvent) {
      run(FlowOperations(project, repository ?: return), history ?: return, selection().ifEmpty { return })
    }

    protected abstract fun isPossible(entries: List<HistoryEntry>): Boolean
    protected abstract fun run(operations: FlowOperations, history: History, entries: List<HistoryEntry>)
  }

  private inner class Undo : EntryAction("undo", AllIcons.Actions.Undo) {
    override fun isPossible(entries: List<HistoryEntry>) = entries.all { !it.isUndone && it.change != null }
    override fun run(operations: FlowOperations, history: History, entries: List<HistoryEntry>) = operations.undo(history, entries)
  }

  private inner class Redo : EntryAction("redo", AllIcons.Actions.Redo) {
    override fun isPossible(entries: List<HistoryEntry>) = entries.all { it.isUndone }
    override fun run(operations: FlowOperations, history: History, entries: List<HistoryEntry>) = operations.redo(history, entries)
  }

  private inner class GoBack : EntryAction("back", AllIcons.Actions.Rollback) {
    override fun isPossible(entries: List<HistoryEntry>) = entries.size == 1 && entries[0] !== history?.entries?.firstOrNull()
    override fun run(operations: FlowOperations, history: History, entries: List<HistoryEntry>) = operations.goBack(history, entries[0])
  }

  private inner class Compare : EntryAction("compare", AllIcons.Actions.Diff) {
    override fun isPossible(entries: List<HistoryEntry>) = entries.size == 1
    override fun run(operations: FlowOperations, history: History, entries: List<HistoryEntry>) = operations.compare(history, entries[0])
  }

  private inner class Refresh : DumbAwareAction(GitflowBundle.message("action.refresh"), GitflowBundle.message("action.refresh.description"), AllIcons.Actions.Refresh) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun actionPerformed(e: AnActionEvent) = reload(fetch = true)
  }
}
