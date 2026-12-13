package dev.restudio.data.console

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.Messages
import dev.restudio.data.DataBundle
import dev.restudio.data.ui.DataConsoleEditor
import javax.swing.Icon

/** The toolbar actions of a console, after its Run action. */
object ConsoleActions {
  fun group(console: DataConsoleEditor, run: AnAction): DefaultActionGroup {
    val script = ConsoleAction(DataBundle.message("action.run.script"), AllIcons.Actions.RunAll) { console.runScript() }
    script.registerCustomShortcutSet(CustomShortcutSet.fromString("meta shift ENTER", "control shift ENTER"), console.editor.contentComponent)
    val format = ConsoleAction(DataBundle.message("action.format"), AllIcons.Actions.ReformatCode, sqlOnly = console) { console.format() }
    // The console has no SQL language, so the IDE reformat does nothing. Its shortcut formats the SQL instead.
    ActionManager.getInstance().getAction(IdeActions.ACTION_EDITOR_REFORMAT)?.shortcutSet
      ?.let { format.registerCustomShortcutSet(it, console.editor.contentComponent) }
    val settings = DefaultActionGroup(DataBundle.message("console.settings"), true).apply {
      templatePresentation.icon = AllIcons.General.GearPlain
      add(Separator.create(DataBundle.message("script.policy")))
      ErrorPolicy.entries.forEach { add(PolicyAction(it)) }
      add(CommitEveryAction())
      add(Separator.create(DataBundle.message("ddl.refresh.title")))
      DdlRefresh.entries.forEach { add(DdlRefreshAction(it)) }
    }
    return DefaultActionGroup(
      run, script, StopAction(console), Separator.getInstance(),
      ConsoleAction(DataBundle.message("action.explain"), AllIcons.Actions.ListFiles, sqlOnly = console) { console.explain(analyze = false) },
      ConsoleAction(DataBundle.message("action.explain.analyze"), AllIcons.Actions.Profile, sqlOnly = console) { console.explain(analyze = true) },
      format, Separator.getInstance(),
      ConsoleAction(DataBundle.message("action.history"), AllIcons.Vcs.History) { console.showHistory() },
      ConsoleAction(DataBundle.message("action.console.new"), AllIcons.General.Add) { console.newConsole() },
      dev.restudio.data.ai.AiActions.group(console),
      settings,
    )
  }

  /** An action that is enabled only in a SQL console when [sqlOnly] is set. */
  private class ConsoleAction(text: String, icon: Icon, private val sqlOnly: DataConsoleEditor? = null, private val perform: () -> Unit) :
    DumbAwareAction(text, null, icon) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = sqlOnly?.isSql != false
    }

    override fun actionPerformed(e: AnActionEvent) = perform()
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private class StopAction(private val console: DataConsoleEditor) : DumbAwareAction(DataBundle.message("action.stop"), null, AllIcons.Actions.Suspend) {
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = console.isRunning
    }

    override fun actionPerformed(e: AnActionEvent) = console.stop()
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private class PolicyAction(private val policy: ErrorPolicy) :
    ToggleAction(DataBundle.message("script.policy." + policy.name.lowercase())), DumbAware {
    override fun isSelected(e: AnActionEvent) = ConsoleSettings.errorPolicy == policy
    override fun setSelected(e: AnActionEvent, state: Boolean) {
      if (state) ConsoleSettings.errorPolicy = policy
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private class CommitEveryAction : DumbAwareAction() {
    override fun update(e: AnActionEvent) {
      val every = ConsoleSettings.commitEvery
      e.presentation.text = if (every > 0) DataBundle.message("script.commit.every", every) else DataBundle.message("script.commit.end")
      e.presentation.isEnabled = ConsoleSettings.errorPolicy == ErrorPolicy.STOP_ROLLBACK
    }

    override fun actionPerformed(e: AnActionEvent) {
      val text = Messages.showInputDialog(
        e.project, DataBundle.message("script.commit.prompt"), DataBundle.message("script.policy"), null,
        ConsoleSettings.commitEvery.toString(), null,
      ) ?: return
      text.trim().toIntOrNull()?.takeIf { it >= 0 }?.let { ConsoleSettings.commitEvery = it }
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }

  private class DdlRefreshAction(private val mode: DdlRefresh) :
    ToggleAction(DataBundle.message("ddl.refresh.mode." + mode.name.lowercase())), DumbAware {
    override fun isSelected(e: AnActionEvent) = ConsoleSettings.ddlRefresh == mode
    override fun setSelected(e: AnActionEvent, state: Boolean) {
      if (state) ConsoleSettings.ddlRefresh = mode
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
  }
}
