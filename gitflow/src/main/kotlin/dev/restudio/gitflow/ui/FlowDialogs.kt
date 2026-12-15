package dev.restudio.gitflow.ui

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.NlsContexts
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.BooleanTableCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.restudio.gitflow.Branches
import dev.restudio.gitflow.ChangePlan
import dev.restudio.gitflow.FinishPreview
import dev.restudio.gitflow.FlowConfig
import dev.restudio.gitflow.GitflowBundle
import dev.restudio.gitflow.HotfixFinish
import dev.restudio.gitflow.HotfixStart
import dev.restudio.gitflow.PlanStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import javax.swing.JComponent
import javax.swing.SwingConstants
import javax.swing.table.AbstractTableModel

/** A row of the change table. [note] tells where the change is, for example its version. */
class ChangeRow(val step: PlanStep?, val title: String, val author: String, val note: String, var isSelected: Boolean = true)

/** What the dialog for a new hotfix does. */
class HotfixRequest(
  val title: @NlsContexts.DialogTitle String,
  val text: String?,
  /** The changes to select from. The steps run in this order. */
  val rows: List<ChangeRow>,
  /** The steps when the rows only inform, as for a return to a version. */
  val fixedSteps: List<PlanStep> = emptyList(),
  /** A text that the user must accept, or null. */
  val confirm: String? = null,
)

private fun html(lines: List<String>): String = "<html>" + lines.joinToString("<br>") { StringUtil.escapeXmlEntities(it) } + "</html>"

private fun files(files: List<String>): String = files.take(5).joinToString() + if (files.size > 5) ", …" else ""

/** Asks for the version of a new hotfix. With a plan, it also shows the changes and the files with a conflict. */
class HotfixDialog(private val project: Project, private val git: IdeGit, private val config: FlowConfig, private val request: HotfixRequest) : DialogWrapper(project) {
  private val versionField = JBTextField()
  private val taskField = JBTextField()
  private val pushBox = JBCheckBox(GitflowBundle.message("dialog.push.branch"))
  private val confirmBox = JBCheckBox(request.confirm.orEmpty())
  private val preview = JBLabel()
  private val table = JBTable(Model())
  private var job: Job? = null
  private var proposal: Job? = null
  private val modality = ModalityState.any().asContextElement()

  val version: String get() = versionField.text.trim()
  val task: String get() = taskField.text.trim()
  val push: Boolean get() = pushBox.isSelected
  val plan: ChangePlan? get() = steps().takeIf { it.isNotEmpty() }?.let { ChangePlan(git, it) }

  private val hasPlan = request.rows.isNotEmpty() || request.fixedSteps.isNotEmpty()

  init {
    title = request.title
    setOKButtonText(GitflowBundle.message("dialog.start.button"))
    table.emptyText.text = GitflowBundle.message("dialog.changes.none")
    if (request.fixedSteps.isEmpty()) table.columnModel.getColumn(0).apply { maxWidth = JBUI.scale(30); cellRenderer = BooleanTableCellRenderer() }
    for (name in listOf("column.change" to 400, "column.author" to 120, "column.version" to 130)) {
      table.getColumn(GitflowBundle.message(name.first)).preferredWidth = JBUI.scale(name.second)
    }
    confirmBox.addActionListener { initValidation() }
    init()
    propose()
    showPreview()
  }

  private fun steps(): List<PlanStep> = request.fixedSteps.ifEmpty { request.rows.filter { it.isSelected }.mapNotNull { it.step } }

  override fun createCenterPanel(): JComponent = panel {
    if (request.text != null) row { text(request.text) }
    row(GitflowBundle.message("dialog.version")) {
      cell(versionField).align(AlignX.FILL).focused().comment(GitflowBundle.message("dialog.version.comment", config.hotfixPrefix, config.production))
    }
    row(GitflowBundle.message("dialog.task")) { cell(taskField).align(AlignX.FILL).comment(GitflowBundle.message("dialog.task.comment")) }
    if (request.rows.isNotEmpty()) row { cell(JBScrollPane(table)).align(Align.FILL) }.resizableRow()
    if (hasPlan) row { cell(preview) }
    if (request.confirm != null) row { cell(confirmBox) }
    row { cell(pushBox) }
  }.apply { if (request.rows.isNotEmpty()) preferredSize = JBUI.size(680, 420) else preferredSize = JBUI.size(460, 150) }

  /** Proposes a version at once, and again after the fetch: a colleague can have a newer version. The text of the user stays. */
  private fun propose() {
    val branches = Branches(git, config)
    proposal = FlowRunner.getInstance(project).scope.launch {
      var last = ""
      for (fetch in listOf(false, true)) {
        val next = runCatching {
          runInterruptible(Dispatchers.IO) {
            if (fetch) branches.fetch()
            branches.nextVersion()
          }
        }.getOrNull() ?: continue
        withContext(Dispatchers.EDT + modality) {
          if (isDisposed || version != last || next == last) return@withContext
          versionField.text = next
          last = next
          if (fetch) showPreview()
        }
      }
    }
  }

  /** Runs the plan without the working folder and shows its result. */
  private fun showPreview() {
    if (!hasPlan) return
    job?.cancel()
    val plan = plan
    preview.foreground = UIUtil.getContextHelpForeground()
    preview.text = GitflowBundle.message(if (plan == null) "dialog.changes.none" else "dialog.preview.running")
    if (plan == null) return
    job = FlowRunner.getInstance(project).scope.launch {
      val result = runCatching {
        runInterruptible(Dispatchers.IO) {
          val start = "refs/remotes/${config.origin}/${config.production}".takeIf { git.commit(it) != null } ?: "refs/heads/${config.production}"
          val result = plan.build(start)
          result to if (result.hasConflict) 0 else git.text("diff", "--name-only", result.start, result.tip).lines().count { it.isNotEmpty() }
        }
      }
      withContext(Dispatchers.EDT + modality) {
        if (isDisposed) return@withContext
        result.onFailure {
          if (it is CancellationException) return@withContext
          preview.foreground = JBColor.RED
          preview.text = html(listOf(it.message ?: it.javaClass.simpleName))
        }
        result.onSuccess { (result, count) ->
          preview.foreground = if (result.hasConflict) JBColor.RED else UIUtil.getLabelForeground()
          preview.text = when {
            result.hasConflict -> html(listOf(GitflowBundle.message("dialog.preview.conflict", plan.steps[result.done].title, files(result.conflict))))
            count == 0 -> GitflowBundle.message("error.plan.empty")
            else -> GitflowBundle.message("dialog.preview.clean", count)
          }
        }
      }
    }
  }

  override fun doValidate(): ValidationInfo? = when {
    version.isEmpty() || !HotfixStart.isValidBranch(config.hotfixBranch(version)) -> ValidationInfo(GitflowBundle.message("error.version", version), versionField)
    hasPlan && steps().isEmpty() -> ValidationInfo(GitflowBundle.message("dialog.changes.none"), table)
    request.confirm != null && !confirmBox.isSelected -> ValidationInfo(GitflowBundle.message("dialog.confirm.error"), confirmBox)
    else -> null
  }

  override fun dispose() {
    job?.cancel()
    proposal?.cancel()
    super.dispose()
  }

  private inner class Model : AbstractTableModel() {
    /** The rows of a fixed plan have no check box. */
    private val first = if (request.fixedSteps.isEmpty()) 0 else 1

    override fun getRowCount() = request.rows.size
    override fun getColumnCount() = 4 - first
    override fun getColumnName(column: Int): String = when (column + first) {
      0 -> ""
      1 -> GitflowBundle.message("column.change")
      2 -> GitflowBundle.message("column.author")
      else -> GitflowBundle.message("column.version")
    }

    override fun getColumnClass(column: Int): Class<*> = if (column + first == 0) Boolean::class.javaObjectType else String::class.java
    override fun isCellEditable(row: Int, column: Int) = column + first == 0
    override fun getValueAt(row: Int, column: Int): Any = request.rows[row].let {
      when (column + first) {
        0 -> it.isSelected
        1 -> it.title
        2 -> it.author
        else -> it.note
      }
    }

    override fun setValueAt(value: Any?, row: Int, column: Int) {
      request.rows[row].isSelected = value == true
      showPreview()
    }
  }
}

/** Shows what the finish of a hotfix does, before the first change. */
class FinishDialog(private val project: Project, private val git: IdeGit, private val config: FlowConfig, branches: List<String>, selected: String?) : DialogWrapper(project) {
  private val branchBox = ComboBox(branches.toTypedArray())
  private val pushBox = JBCheckBox(GitflowBundle.message("finish.push", listOfNotNull(config.production, config.develop).joinToString()))
  private val preview = JBLabel()
  private var job: Job? = null
  private val modality = ModalityState.any().asContextElement()

  val branch: String get() = branchBox.selectedItem as String
  val push: Boolean get() = pushBox.isSelected

  init {
    preview.verticalAlignment = SwingConstants.TOP
    title = GitflowBundle.message("finish.title")
    setOKButtonText(GitflowBundle.message("finish.button"))
    if (selected != null) branchBox.selectedItem = selected
    branchBox.addActionListener { showPreview() }
    init()
    showPreview()
  }

  override fun createCenterPanel(): JComponent = panel {
    row(GitflowBundle.message("finish.branch")) { cell(branchBox).align(AlignX.FILL).focused() }
    row { text(GitflowBundle.message(if (config.develop == null) "finish.steps.production" else "finish.steps", config.production, config.develop.orEmpty())) }
    row { cell(JBScrollPane(preview).apply { border = JBUI.Borders.empty() }).align(Align.FILL) }.resizableRow()
    row { cell(pushBox) }
  }.apply { preferredSize = JBUI.size(560, 320) }

  private fun showPreview() {
    job?.cancel()
    isOKActionEnabled = false
    preview.foreground = UIUtil.getContextHelpForeground()
    preview.text = GitflowBundle.message("finish.preview.running")
    val branch = branch
    job = FlowRunner.getInstance(project).scope.launch {
      val result = runCatching { runInterruptible(Dispatchers.IO) { HotfixFinish(git, config, branch).preview() } }
      withContext(Dispatchers.EDT + modality) {
        if (isDisposed) return@withContext
        result.onFailure { if (it !is CancellationException) show(listOf(it.message ?: it.javaClass.simpleName), true) }
        result.onSuccess {
          isOKActionEnabled = !it.isDirty
          show(lines(it), it.isDirty || it.conflicts.isNotEmpty())
        }
      }
    }
  }

  private fun lines(preview: FinishPreview): List<String> = buildList {
    if (preview.isDirty) add(GitflowBundle.message("error.dirty"))
    for ((target, files) in preview.conflicts) add(GitflowBundle.message("finish.preview.conflict", target, files(files)))
    if (preview.commits.isEmpty()) add(GitflowBundle.message("finish.preview.continue")) else {
      if (preview.conflicts.isEmpty()) add(GitflowBundle.message("finish.preview.clean"))
      add(GitflowBundle.message("finish.preview.commits", preview.commits.size))
      preview.commits.take(10).forEach { add("• ${it.subject} (${it.author})") }
      if (preview.commits.size > 10) add("…")
    }
  }

  private fun show(lines: List<String>, isProblem: Boolean) {
    preview.foreground = if (isProblem) JBColor.RED else UIUtil.getLabelForeground()
    preview.text = html(lines)
  }

  override fun dispose() {
    job?.cancel()
    super.dispose()
  }
}
