package dev.restudio.gitflow.ui

import com.intellij.ide.BrowserUtil
import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vcs.AbstractVcsHelper
import com.intellij.openapi.vcs.changes.ui.ChangesViewContentManager
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import dev.restudio.gitflow.BranchKind
import dev.restudio.gitflow.BranchMerge
import dev.restudio.gitflow.BranchStart
import dev.restudio.gitflow.Branches
import dev.restudio.gitflow.FeatureTake
import dev.restudio.gitflow.FlowConfig
import dev.restudio.gitflow.FlowException
import dev.restudio.gitflow.GitflowBundle
import dev.restudio.gitflow.History
import dev.restudio.gitflow.HistoryEntry
import dev.restudio.gitflow.HotfixStart
import dev.restudio.gitflow.MergeRequest
import dev.restudio.gitflow.PlanStep
import dev.restudio.gitflow.Tasks
import git4idea.changes.GitChangeUtils
import git4idea.repo.GitRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Asks the user and runs the operations in [repository]. Call the functions on the EDT. */
class FlowOperations(private val project: Project, private val repository: GitRepository) {
  private val runner = FlowRunner.getInstance(project)
  private val git = IdeGit(repository)

  /** Reads something in the background and gives it to [use] on the EDT. */
  private fun <T> withData(read: (FlowConfig) -> T, use: (FlowConfig, T) -> Unit) {
    runner.scope.launch {
      try {
        val (config, data) = runner.read(GitflowBundle.message("progress.read")) {
          val config = FlowConfig.load(git) ?: throw FlowException(GitflowBundle.message("error.no.production"))
          config to read(config)
        }
        withContext(Dispatchers.EDT) { use(config, data) }
      }
      catch (e: CancellationException) {
        throw e
      }
      catch (e: FlowException) {
        runner.notify(e.message.orEmpty(), NotificationType.ERROR)
      }
    }
  }

  fun startHotfix() = withData({}) { config, _ -> start(config, HotfixRequest(GitflowBundle.message("start.title"), null, emptyList())) }

  /** Takes the [entries] back and keeps all the other changes. The newest one goes first, so the changes fit. */
  fun undo(history: History, entries: List<HistoryEntry>) = withData({}) { config, _ ->
    val rows = history.entries.filter { it in entries }.mapNotNull { entry -> entry.change?.let { row(entry, PlanStep.Undo(it)) } }
    start(config, HotfixRequest(GitflowBundle.message("undo.title"), GitflowBundle.message("undo.text"), rows))
  }

  fun redo(history: History, entries: List<HistoryEntry>) = withData({}) { config, _ ->
    val rows = history.entries.filter { it in entries }.asReversed().mapNotNull { entry -> entry.change?.let { row(entry, PlanStep.Redo(it)) } }
    start(config, HotfixRequest(GitflowBundle.message("redo.title"), GitflowBundle.message("redo.text"), rows))
  }

  /** Makes the files equal to [entry]. The dialog lists what goes away, and the work without a version needs a confirmation. */
  fun goBack(history: History, entry: HistoryEntry) = withData({}) { config, _ ->
    val lost = history.after(entry)
    val others = lost.count { !it.isVersion }
    start(config, HotfixRequest(
      GitflowBundle.message("back.title", entry.title),
      GitflowBundle.message("back.text", entry.title),
      lost.map { row(it, null) },
      listOf(PlanStep.Return(entry.commit.hash, entry.title)),
      if (others > 0) GitflowBundle.message("back.confirm", others) else null,
    ))
  }

  fun chooseGoBack() = chooseVersion("choose.back", { history, entry -> entry !== history.entries.first() }) { history, entry -> goBack(history, entry) }

  fun chooseUndo() = chooseVersion("choose.undo", { _, entry -> !entry.isUndone && entry.change != null }) { history, entry -> undo(history, listOf(entry)) }

  fun chooseRedo() = chooseVersion("choose.redo", { _, entry -> entry.isUndone && entry.change != null }) { history, entry -> redo(history, listOf(entry)) }

  /** Shows the versions that fit [isPossible], the newest one first, and gives the selected one to [use]. */
  private fun chooseVersion(key: String, isPossible: (History, HistoryEntry) -> Boolean, use: (History, HistoryEntry) -> Unit) =
    withData({ config -> History.load(git, config) }) { _, history ->
      val versions = history.entries.filter { it.isVersion && isPossible(history, it) }
      if (versions.isEmpty()) {
        Messages.showInfoMessage(project, GitflowBundle.message("$key.none"), GitflowBundle.message("notify.title"))
        return@withData
      }
      JBPopupFactory.getInstance().createPopupChooserBuilder(versions)
        .setTitle(GitflowBundle.message(key))
        .setRenderer(textListCellRenderer("") { label(it) })
        .setNamerForFiltering { label(it) }
        .setItemChosenCallback { use(history, it) }
        .createPopup()
        .showCenteredInCurrentWindow(project)
    }

  fun undoTasks() {
    val text = Messages.showInputDialog(project, GitflowBundle.message("tasks.text"), GitflowBundle.message("tasks.title"), null) ?: return
    val tasks = Tasks.find(text.uppercase())
    if (tasks.isEmpty()) {
      Messages.showErrorDialog(project, GitflowBundle.message("tasks.error", text), GitflowBundle.message("tasks.title"))
      return
    }
    withData({ config -> History.load(git, config).changes(tasks) }) { config, changes ->
      if (changes.isEmpty()) {
        Messages.showInfoMessage(project, GitflowBundle.message("tasks.none", tasks.joinToString(), config.production, History.LIMIT), GitflowBundle.message("tasks.title"))
        return@withData
      }
      val rows = changes.map {
        val note = it.entry.deliveredIn ?: GitflowBundle.message("state.no.version")
        ChangeRow(PlanStep.Undo(it.change), if (it.change == it.entry.change) label(it.entry) else it.change.title, it.change.author, if (it.isSure) note else GitflowBundle.message("tasks.unsure", note), it.isSure && !it.entry.isUndone)
      }
      start(config, HotfixRequest(GitflowBundle.message("tasks.dialog.title", tasks.joinToString()), GitflowBundle.message("tasks.dialog.text"), rows))
    }
  }

  fun compare(history: History, entry: HistoryEntry) {
    runner.scope.launch {
      val changes = runner.read(GitflowBundle.message("progress.read")) { GitChangeUtils.getDiff(repository, entry.commit.hash, history.tip, true) }.orEmpty()
      withContext(Dispatchers.EDT) {
        AbstractVcsHelper.getInstance(project).showWhatDiffersBrowser(changes, GitflowBundle.message("compare.title", entry.title, history.ref.removePrefix("refs/remotes/").removePrefix("refs/heads/")))
      }
    }
  }

  /** A version number alone does not tell the content, so the text has the last commit too. */
  private fun label(entry: HistoryEntry): String =
    listOfNotNull(entry.title, entry.ownCommits.lastOrNull()?.subject.takeIf { entry.isVersion && it != entry.title }).joinToString(": ")

  private fun row(entry: HistoryEntry, step: PlanStep?) =
    ChangeRow(step, label(entry), entry.commit.author, if (entry.isVersion) "" else entry.deliveredIn ?: GitflowBundle.message("state.no.version"))

  private fun start(config: FlowConfig, request: HotfixRequest) {
    val dialog = HotfixDialog(project, git, config, request)
    if (!dialog.showAndGet()) return
    val version = dialog.version
    val task = dialog.task
    val push = dialog.push
    val plan = dialog.plan
    val branch = config.hotfixBranch(version)
    runner.change(GitflowBundle.message("progress.start", branch), repository, {
      HotfixStart(git, config).start(version, task, push, plan, IdeConflictResolver(project, repository))
    }) {
      val text = GitflowBundle.message(if (plan == null) "notify.started" else "notify.started.plan", branch)
      runner.notify(text, NotificationType.INFORMATION, *if (plan == null) emptyArray() else arrayOf(GitflowBundle.message("action.finish") to ::finishHotfix))
    }
  }

  fun finishHotfix() = finish("finish.title", "finish.none", listOf(BranchKind.HOTFIX))

  /** The finish of all the kinds but the hotfix, which has its own place in the menu. */
  fun finishBranch() = finish("finish.branch.title", "finish.branch.none", listOf(BranchKind.FEATURE, BranchKind.BUGFIX, BranchKind.RELEASE))

  private fun finish(title: String, none: String, kinds: List<BranchKind>) = withData({ config ->
    Branches(git, config).all().filter { config.kind(it)?.first in kinds } to git.currentBranch()
  }) { config, (branches, current) ->
    if (branches.isEmpty()) {
      Messages.showInfoMessage(project, GitflowBundle.message(none, kinds.joinToString { config.prefix(it) }), GitflowBundle.message(title))
      return@withData
    }
    val dialog = FinishDialog(project, git, config, GitflowBundle.message(title), branches, current?.takeIf { it in branches } ?: branches.last())
    if (!dialog.showAndGet()) return@withData
    val branch = dialog.source
    val push = dialog.push
    val isVersion = config.kind(branch)!!.first.isVersion
    runner.change(GitflowBundle.message("progress.finish", branch), repository, {
      FinishDialog.operation(git, config, branch).finish(push, IdeConflictResolver(project, repository))
    }) {
      val text = when {
        push -> "notify.finished.pushed"
        isVersion -> "notify.finished"
        else -> "notify.finished.feature"
      }
      // The test servers do not have the new version yet.
      val update = if (isVersion && config.environments.isNotEmpty()) arrayOf(GitflowBundle.message("action.update", config.environments.joinToString()) to ::updateEnvironments) else emptyArray()
      runner.notify(GitflowBundle.message(text, branch), NotificationType.INFORMATION, *update)
    }
  }

  fun startBranch(kind: BranchKind) = withData({ config ->
    Triple(BranchStart(git, config).bases(kind), if (kind == BranchKind.RELEASE) Branches(git, config).nextRelease() else null, Branches(git, config).isShared)
  }) { config, (bases, version, isShared) ->
    if (bases.isEmpty()) {
      Messages.showInfoMessage(project, GitflowBundle.message("branch.no.version"), GitflowBundle.message("branch.title.${kind.id}"))
      return@withData
    }
    val dialog = StartBranchDialog(project, config, kind, bases, version, isShared)
    if (!dialog.showAndGet()) return@withData
    val branch = config.branch(kind, dialog.name)
    runner.change(GitflowBundle.message("progress.start", branch), repository, {
      BranchStart(git, config).start(kind, dialog.name, dialog.base, dialog.push)
      true
    }) { runner.notify(GitflowBundle.message("notify.started", branch), NotificationType.INFORMATION) }
  }

  /** Merges the work into the branch of a test server, and stays on the current branch. */
  fun sendToEnvironment() = withWork("send.title") { config, work, current ->
    val others = Branches(git, config).let { it.all() - listOfNotNull(config.production, config.develop).toSet() - config.environments.toSet() }
    val targets = config.environments + others
    // The last target is the usual one. Without an environment branch, the user must select.
    ({
      val last = PropertiesComponent.getInstance(project).getValue(LAST_ENVIRONMENT)
      val dialog = SendDialog(project, git, config, work, current, targets, last?.takeIf { it in config.environments } ?: config.environments.firstOrNull())
      if (dialog.showAndGet()) {
        val source = dialog.source
        val target = dialog.target
        val push = dialog.push
        PropertiesComponent.getInstance(project).setValue(LAST_ENVIRONMENT, target)
        runner.change(GitflowBundle.message("progress.send", source, target), repository, {
          if (target !in config.environments) git.text("config", "--local", FlowConfig.ENVIRONMENTS, (config.environments + target).joinToString(" "))
          BranchMerge(git, config, source, target).run(push, IdeConflictResolver(project, repository))
        }) {
          runner.notify(GitflowBundle.message(if (push) "notify.sent.pushed" else "notify.sent", source, target), NotificationType.INFORMATION)
        }
      }
    })
  }

  /** Brings the work of a branch into a hotfix that is open, or into a new one. */
  fun takeIntoHotfix() = withWork("take.title") { config, work, current ->
    val branches = Branches(git, config)
    val hotfixes = branches.hotfixVersions()
    val next = branches.nextVersion()
    ({
      val sources = work.filter { config.hotfixVersion(it) == null }
      if (sources.isEmpty()) Messages.showInfoMessage(project, GitflowBundle.message("work.none"), GitflowBundle.message("take.title"))
      else {
        val dialog = TakeDialog(project, git, config, sources, current?.takeIf { it in sources }, hotfixes, next)
        if (dialog.showAndGet()) {
          val source = dialog.source
          val version = dialog.version
          val push = dialog.push
          val branch = config.hotfixBranch(version)
          runner.change(GitflowBundle.message("progress.send", source, branch), repository, {
            FeatureTake(git, config, source).run(branch, version !in hotfixes, push, IdeConflictResolver(project, repository))
          }) {
            runner.notify(GitflowBundle.message("notify.taken", source, branch), NotificationType.INFORMATION, GitflowBundle.message("action.finish") to ::finishHotfix)
          }
        }
      }
    })
  }

  /** Merges the production branch into the branches of the test servers. */
  fun updateEnvironments() = withData({}) { config, _ ->
    if (config.environments.isEmpty()) {
      Messages.showInfoMessage(project, GitflowBundle.message("update.none", FlowConfig.ENVIRONMENTS), GitflowBundle.message("update.title"))
      return@withData
    }
    val dialog = UpdateDialog(project, git, config)
    if (!dialog.showAndGet()) return@withData
    val targets = dialog.targets
    val push = dialog.push
    runner.change(GitflowBundle.message("progress.send", config.production, targets.joinToString()), repository, {
      targets.all { BranchMerge(git, config, config.production, it).run(push, IdeConflictResolver(project, repository)) }
    }) {
      runner.notify(GitflowBundle.message(if (push) "notify.sent.pushed" else "notify.sent", config.production, targets.joinToString()), NotificationType.INFORMATION)
    }
  }

  /** Pushes the branch and opens the page for a new merge request. The user sends the request on that page. */
  fun createMergeRequest() = withWork("request.title") { config, work, current ->
    val branches = Branches(git, config)
    val bases = work.associateWith(branches::base)
    val remote = git.run("remote", "get-url", config.origin).out.trim()
    ({
      val targets = listOfNotNull(config.develop, config.production) + config.environments
      if (MergeRequest.page(remote, git.root, "a", "b") == null) {
        Messages.showInfoMessage(project, GitflowBundle.message("request.no.page", config.origin), GitflowBundle.message("request.title"))
      }
      else {
        val dialog = RequestDialog(project, work, current, (bases.values + targets).distinct(), bases)
        if (dialog.showAndGet()) {
          val source = dialog.source
          val target = dialog.target
          runner.change(GitflowBundle.message("progress.push", source), repository, {
            git.text("push", "--set-upstream", config.origin, "refs/heads/$source:refs/heads/$source")
            true
          }) { BrowserUtil.browse(MergeRequest.page(remote, git.root, source, target)!!) }
        }
      }
    })
  }

  /** Gives the branches with work to [read] in the background, and then runs its result on the EDT. */
  private fun withWork(title: String, read: (FlowConfig, List<String>, String?) -> () -> Unit) = withData({ config ->
    val work = Branches(git, config).work()
    val current = git.currentBranch()?.takeIf { it in work }
    if (work.isEmpty()) null else read(config, listOfNotNull(current) + (work - listOfNotNull(current).toSet()), current)
  }) { _, show ->
    if (show == null) Messages.showInfoMessage(project, GitflowBundle.message("work.none"), GitflowBundle.message(title)) else show()
  }

  companion object {
    private const val LAST_ENVIRONMENT = "dev.restudio.gitflow.environment"

    fun showVersions(project: Project) {
      val tab = VersionsTab.NAME
      ChangesViewContentManager.getToolWindowFor(project, tab)?.activate { ChangesViewContentManager.getInstance(project).selectContent(tab) }
    }
  }
}
