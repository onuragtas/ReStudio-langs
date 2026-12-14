package dev.restudio.data.ui

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.ui.EditorTextField
import javax.swing.JComponent
import javax.swing.JTable
import javax.swing.text.JTextComponent

/**
 * The shortcuts of the data editors, the consoles and the Databases tree.
 *
 * `plugin.xml` has an empty action for each entry. It gives the default keys and a place in Settings | Keymap. The real
 * actions use its keys only inside their component, so the same keys keep their usual function in the other editors.
 */
enum class DataShortcut(name: String) {
  REFRESH("Refresh"),
  SUBMIT("Submit"),
  REVERT("Revert"),
  ADD("Add"),
  DELETE("Delete"),
  CLONE("Clone"),
  FILTER("Filter"),
  RUN_STATEMENT("RunStatement"),
  RUN_SCRIPT("RunScript"),
  GENERATE_QUERY("GenerateQuery");

  val actionId: String = "ReStudio.Data.$name"
}

/** Gives this action the keys of [shortcut] while the focus is in one of [components]. A change of the keymap applies at once. */
internal fun <T : AnAction> T.withShortcut(shortcut: DataShortcut, vararg components: JComponent): T {
  val keys = ActionManager.getInstance().getAction(shortcut.actionId)?.shortcutSet ?: return this
  for (component in components) registerCustomShortcutSet(keys, component)
  return this
}

/** Runs [run] on the keys of [shortcut], for a function without a button. */
internal fun JComponent.onShortcut(shortcut: DataShortcut, enabled: () -> Boolean = { true }, run: () -> Unit) {
  object : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) {
      e.presentation.isEnabled = enabled()
    }

    override fun actionPerformed(e: AnActionEvent) = run()
  }.withShortcut(shortcut, this)
}

/** The filter keys in this component move the focus to [field] and select its text. */
internal fun JComponent.filterShortcut(field: () -> JComponent) = onShortcut(DataShortcut.FILTER) {
  field().let {
    it.requestFocusInWindow()
    if (it is JTextComponent) it.selectAll() else (it as? EditorTextField)?.selectAll()
  }
}

/** Takes the text of the open cell editor into the model, so the next step sees this change too. */
internal fun JTable.finishEditing() {
  if (isEditing) cellEditor?.stopCellEditing()
}
