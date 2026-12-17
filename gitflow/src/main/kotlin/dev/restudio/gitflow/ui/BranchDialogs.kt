package dev.restudio.gitflow.ui

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.NlsContexts
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.gitflow.BranchFinish
import dev.restudio.gitflow.BranchKind
import dev.restudio.gitflow.BranchMerge
import dev.restudio.gitflow.Branches
import dev.restudio.gitflow.FeatureFinish
import dev.restudio.gitflow.FeatureTake
import dev.restudio.gitflow.FinishPreview
import dev.restudio.gitflow.FlowCommit
import dev.restudio.gitflow.FlowConfig
import dev.restudio.gitflow.GitflowBundle
import dev.restudio.gitflow.HotfixFinish
import dev.restudio.gitflow.HotfixStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import javax.swing.JComponent
import javax.swing.SwingConstants

/** What a preview tells: the lines, and if they are about a problem. Without [isPossible], the user cannot go on. */
class PreviewText(val lines: List<String>, val isProblem: Boolean = false, val isPossible: Boolean = true)

/** A dialog that computes its result before the first change, and shows it. */
abstract class PreviewDialog(private val project: Project, title: @NlsContexts.DialogTitle String, button: @NlsContexts.Button String) : DialogWrapper(project) {
  private val preview = JBLabel().apply { verticalAlignment = SwingConstants.TOP }
  private var job: Job? = null
  private val modality = ModalityState.any().asContextElement()

  init {
    this.title = title
    setOKButtonText(button)
  }

  /** The work for the preview. The function reads the fields on the EDT, and the result runs in the background. */
  protected abstract fun preview(): (() -> PreviewText)?

  protected fun Panel.previewRow() {
    row { cell(JBScrollPane(preview).apply { border = JBUI.Borders.empty() }).align(Align.FILL) }.resizableRow()
  }

  protected fun showPreview() {
    job?.cancel()
    isOKActionEnabled = false
    val work = preview()
    preview.foreground = UIUtil.getContextHelpForeground()
    preview.text = if (work == null) "" else GitflowBundle.message("finish.preview.running")
    if (work == null) return
    job = FlowRunner.getInstance(project).scope.launch {
      // Each letter in a text field starts a new preview.
      delay(200)
      val result = runCatching { runInterruptible(Dispatchers.IO) { work() } }
      withContext(Dispatchers.EDT + modality) {
        if (isDisposed) return@withContext
        val text = result.getOrElse {
          if (it is CancellationException) return@withContext
          PreviewText(listOf(it.message ?: it.javaClass.simpleName), isProblem = true, isPossible = false)
        }
        isOKActionEnabled = text.isPossible
        preview.foreground = if (text.isProblem) JBColor.RED else UIUtil.getLabelForeground()
        preview.text = html(text.lines)
      }
    }
  }

  override fun dispose() {
    job?.cancel()
    super.dispose()
  }

  protected companion object {
    fun commits(commits: List<FlowCommit>): List<String> = buildList {
      add(GitflowBundle.message("finish.preview.commits", commits.size))
      commits.take(10).forEach { add("• ${it.subject} (${it.author})") }
      if (commits.size > 10) add("…")
    }

    /** The text of a merge into one [target], which keeps the two branches. */
    fun merge(target: String, preview: FinishPreview): PreviewText {
      val conflict = preview.conflicts[target]
      val lines = buildList {
        if (conflict != null) add(GitflowBundle.message("preview.conflict", target, files(conflict)))
        if (conflict != null && preview.isDirty) add(GitflowBundle.message("preview.dirty"))
        if (preview.commits.isEmpty()) add(GitflowBundle.message("preview.nothing", target)) else {
          if (conflict == null) add(GitflowBundle.message("preview.clean"))
          addAll(commits(preview.commits))
        }
      }
      return PreviewText(lines, conflict != null, conflict == null || !preview.isDirty)
    }
  }
}

/** Shows what the finish of a branch does, before the first change. */
class FinishDialog(
  project: Project, private val git: IdeGit, private val config: FlowConfig, title: @NlsContexts.DialogTitle String, branches: List<String>, selected: String,
) : PreviewDialog(project, title, GitflowBundle.message("finish.button")) {
  private val branchBox = ComboBox(branches.toTypedArray())
  private val pushBox = JBCheckBox()
  private val steps = JBLabel()
  private val isHotfix = branches.all { config.hotfixVersion(it) != null }

  val source: String get() = branchBox.selectedItem as String
  val push: Boolean get() = pushBox.isSelected

  init {
    branchBox.selectedItem = selected
    branchBox.addActionListener { change() }
    init()
    change()
  }

  override fun createCenterPanel(): JComponent = panel {
    row(GitflowBundle.message(if (isHotfix) "finish.branch" else "finish.branch.any")) { cell(branchBox).align(AlignX.FILL).focused() }
    row { cell(steps) }
    previewRow()
    row { cell(pushBox) }
  }.apply { preferredSize = JBUI.size(600, 320) }

  private fun change() {
    val targets = listOfNotNull(config.production, config.develop)
    if (config.kind(source)!!.first.isVersion) {
      steps.text = html(listOf(GitflowBundle.message(if (config.develop == null) "finish.steps.production" else "finish.steps", config.production, config.develop.orEmpty())))
      pushBox.text = GitflowBundle.message("finish.push", targets.joinToString())
    }
    showPreview()
  }

  override fun preview(): () -> PreviewText {
    val branch = source
    return {
      val operation = operation(git, config, branch)
      val preview = operation.preview()
      if (operation is FeatureFinish) javax.swing.SwingUtilities.invokeLater {
        if (source == branch) {
          steps.text = html(listOf(GitflowBundle.message("finish.steps.feature", operation.target)))
          pushBox.text = GitflowBundle.message("finish.push.feature", operation.target)
        }
      }
      PreviewText(lines(preview), preview.isDirty || preview.conflicts.isNotEmpty(), !preview.isDirty)
    }
  }

  private fun lines(preview: FinishPreview): List<String> = buildList {
    if (preview.isDirty) add(GitflowBundle.message("error.dirty"))
    for ((target, files) in preview.conflicts) add(GitflowBundle.message("finish.preview.conflict", target, files(files)))
    if (preview.commits.isEmpty()) add(GitflowBundle.message("finish.preview.continue")) else {
      if (preview.conflicts.isEmpty()) add(GitflowBundle.message("finish.preview.clean"))
      addAll(commits(preview.commits))
    }
  }

  companion object {
    fun operation(git: IdeGit, config: FlowConfig, branch: String): BranchFinish =
      if (config.kind(branch)?.first?.isVersion == true) HotfixFinish(git, config, branch) else FeatureFinish(git, config, branch)
  }
}

/** Asks for the name and the start of a new branch. */
class StartBranchDialog(
  project: Project, private val config: FlowConfig, private val kind: BranchKind, bases: List<String>, version: String?, private val isShared: Boolean,
) : DialogWrapper(project) {
  private val nameField = JBTextField(version.orEmpty())
  private val baseBox = ComboBox(bases.toTypedArray())
  private val pushBox = JBCheckBox(GitflowBundle.message("dialog.push.branch"))

  val name: String get() = nameField.text.trim().replace(' ', '-')
  val base: String get() = baseBox.selectedItem as String
  val push: Boolean get() = pushBox.isSelected

  init {
    title = GitflowBundle.message("branch.title.${kind.id}")
    setOKButtonText(GitflowBundle.message("dialog.start.button"))
    init()
  }

  override fun createCenterPanel(): JComponent = panel {
    row(GitflowBundle.message(if (kind.isVersion) "dialog.version" else "branch.name")) {
      cell(nameField).align(AlignX.FILL).focused().comment(GitflowBundle.message("branch.name.comment", config.prefix(kind)))
    }
    row(GitflowBundle.message("branch.base")) { cell(baseBox).align(AlignX.FILL) }
    if (isShared) row { cell(pushBox) }
  }.apply { preferredSize = JBUI.size(440, 130) }

  override fun doValidate(): ValidationInfo? =
    if (HotfixStart.isValidBranch(config.branch(kind, name))) null else ValidationInfo(GitflowBundle.message("error.name", name), nameField)
}

/** Selects the test branch for the work, and shows what goes there. */
class SendDialog(
  project: Project, private val git: IdeGit, private val config: FlowConfig, sources: List<String>, current: String?, targets: List<String>, selected: String?,
) : PreviewDialog(project, GitflowBundle.message("send.title"), GitflowBundle.message("send.button")) {
  private val sourceBox = ComboBox(sources.toTypedArray())
  private val targetBox = ComboBox(targets.toTypedArray())
  private val isShared = git.repository.remotes.any { it.name == config.origin }
  private val pushBox = JBCheckBox(GitflowBundle.message("send.push"), isShared)

  val source: String get() = sourceBox.selectedItem as String
  val target: String get() = targetBox.selectedItem as String
  val push: Boolean get() = pushBox.isSelected

  init {
    if (current != null) sourceBox.selectedItem = current
    targetBox.selectedItem = selected
    for (box in listOf(sourceBox, targetBox)) box.addActionListener { showPreview() }
    init()
    showPreview()
  }

  override fun createCenterPanel(): JComponent = panel {
    row(GitflowBundle.message("send.source")) { cell(sourceBox).align(AlignX.FILL) }
    row(GitflowBundle.message("send.target")) {
      cell(targetBox).align(AlignX.FILL).focused().comment(GitflowBundle.message("send.target.comment", FlowConfig.ENVIRONMENTS))
    }
    previewRow()
    if (isShared) row { cell(pushBox) }
  }.apply { preferredSize = JBUI.size(560, 320) }

  override fun preview(): (() -> PreviewText)? {
    val source = source
    val target = targetBox.selectedItem as String? ?: return null
    if (source == target) return null
    return { merge(target, BranchMerge(git, config, source, target).preview()) }
  }
}

/** Selects the hotfix for the work of a branch. */
class TakeDialog(
  project: Project, private val git: IdeGit, private val config: FlowConfig, sources: List<String>, current: String?, private val versions: List<String>, next: String?,
) : PreviewDialog(project, GitflowBundle.message("take.title"), GitflowBundle.message("take.button")) {
  private val sourceBox = ComboBox(sources.toTypedArray())
  private val versionBox = ComboBox((versions + listOfNotNull(next)).distinct().toTypedArray()).apply { isEditable = true }
  private val pushBox = JBCheckBox(GitflowBundle.message("take.push"))

  val source: String get() = sourceBox.selectedItem as String
  val version: String get() = versionBox.editor.item?.toString().orEmpty().trim()
  val push: Boolean get() = pushBox.isSelected

  init {
    if (current != null) sourceBox.selectedItem = current
    for (box in listOf(sourceBox, versionBox)) box.addActionListener { showPreview() }
    init()
    showPreview()
  }

  override fun createCenterPanel(): JComponent = panel {
    row(GitflowBundle.message("send.source")) { cell(sourceBox).align(AlignX.FILL).focused() }
    row(GitflowBundle.message("take.version")) {
      cell(versionBox).align(AlignX.FILL).comment(GitflowBundle.message("take.version.comment", config.production))
    }
    previewRow()
    row { cell(pushBox) }
  }.apply { preferredSize = JBUI.size(560, 340) }

  override fun doValidate(): ValidationInfo? =
    if (version.isNotEmpty() && HotfixStart.isValidBranch(config.hotfixBranch(version))) null else ValidationInfo(GitflowBundle.message("error.version", version), versionBox)

  override fun preview(): () -> PreviewText {
    val source = source
    val branch = version.takeIf { it in versions }?.let(config::hotfixBranch)
    return {
      val branches = Branches(git, config)
      branches.fetch()
      if (branch != null) branches.update(branch)
      val take = FeatureTake(git, config, source)
      val work = take.work()
      val conflicts = if (work.commits.isEmpty()) emptyList() else take.conflicts(work, branch)
      val isDirty = git.text("status", "--porcelain", "--untracked-files=no").isNotEmpty()
      val lines = buildList {
        if (isDirty) add(GitflowBundle.message("error.dirty"))
        if (conflicts.isNotEmpty()) add(GitflowBundle.message("preview.conflict", branch ?: config.production, files(conflicts)))
        if (work.commits.isEmpty()) add(GitflowBundle.message("error.take.empty", source)) else {
          if (conflicts.isEmpty()) add(GitflowBundle.message("preview.clean"))
          if (work.base != null) add(GitflowBundle.message("take.only", config.develop.orEmpty(), work.commits.size))
          addAll(commits(work.commits))
        }
      }
      PreviewText(lines, isDirty || conflicts.isNotEmpty() || work.commits.isEmpty(), !isDirty && work.commits.isNotEmpty())
    }
  }
}

/** Selects the test branches that get the production branch. */
class UpdateDialog(project: Project, private val git: IdeGit, private val config: FlowConfig) :
  PreviewDialog(project, GitflowBundle.message("update.title"), GitflowBundle.message("update.button")) {
  private val boxes = config.environments.map { JBCheckBox(it, true) }
  private val isShared = git.repository.remotes.any { it.name == config.origin }
  private val pushBox = JBCheckBox(GitflowBundle.message("update.push"), isShared)

  val targets: List<String> get() = boxes.filter { it.isSelected }.map { it.text }
  val push: Boolean get() = pushBox.isSelected

  init {
    boxes.forEach { box -> box.addActionListener { showPreview() } }
    init()
    showPreview()
  }

  override fun createCenterPanel(): JComponent = panel {
    row { text(GitflowBundle.message("update.text", config.production)) }
    for (box in boxes) row { cell(box) }
    previewRow()
    if (isShared) row { cell(pushBox) }
  }.apply { preferredSize = JBUI.size(520, 300) }

  override fun preview(): (() -> PreviewText)? {
    val targets = targets.ifEmpty { return null }
    return {
      val texts = targets.map { merge(it, BranchMerge(git, config, config.production, it).preview()) to it }
      PreviewText(texts.flatMap { (text, target) -> listOf("$target:") + text.lines }, texts.any { it.first.isProblem }, texts.all { it.first.isPossible })
    }
  }
}

/** Selects the branches of a merge request. */
class RequestDialog(project: Project, sources: List<String>, current: String?, targets: List<String>, private val bases: Map<String, String>) : DialogWrapper(project) {
  private val sourceBox = ComboBox(sources.toTypedArray())
  private val targetBox = ComboBox(targets.toTypedArray())

  val source: String get() = sourceBox.selectedItem as String
  val target: String get() = targetBox.selectedItem as String

  init {
    title = GitflowBundle.message("request.title")
    setOKButtonText(GitflowBundle.message("request.button"))
    if (current != null) sourceBox.selectedItem = current
    targetBox.selectedItem = bases[source]
    sourceBox.addActionListener { targetBox.selectedItem = bases[source] }
    init()
  }

  override fun createCenterPanel(): JComponent = panel {
    row(GitflowBundle.message("send.source")) { cell(sourceBox).align(AlignX.FILL) }
    row(GitflowBundle.message("request.target")) { cell(targetBox).align(AlignX.FILL).focused() }
    row { text(GitflowBundle.message("request.text")) }
  }.apply { preferredSize = JBUI.size(460, 140) }
}
