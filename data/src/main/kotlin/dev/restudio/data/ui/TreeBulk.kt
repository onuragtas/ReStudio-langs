package dev.restudio.data.ui

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.speedSearch.SpeedSearchSupply
import dev.restudio.data.DataBundle
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode

/** The parts of the tree actions that work on more than one selected row. */
internal object TreeBulk {
  /** The selected rows of [tree] from top to bottom. A row below another selected row is not in the list: its parent covers it. */
  fun topRows(tree: JTree): List<DefaultMutableTreeNode> {
    val paths = tree.selectionPaths.orEmpty()
    val selected = paths.mapTo(HashSet()) { it.lastPathComponent }
    return paths.sortedBy(tree::getRowForPath).mapNotNull { it.lastPathComponent as? DefaultMutableTreeNode }
      .filter { row -> generateSequence(row.parent) { it.parent }.none { it in selected } }
  }

  /** [items], one on each line. A long list ends with the count of the items that it does not show. */
  fun list(items: List<String>): String =
    (items.take(MAX_LINES) + listOfNotNull(DataBundle.message("bulk.more", items.size - MAX_LINES).takeIf { items.size > MAX_LINES })).joinToString("\n")

  /** The result of [run]: the count of the items that ran, and the error of each item that did not. */
  class Result<T>(val done: Int, val failed: List<Pair<T, Throwable>>)

  /**
   * Runs [action] on each item. An item that fails runs again after the others, while at least one more item runs. Thus
   * the order of the selection does not matter for objects that need each other, for example tables with foreign keys.
   */
  fun <T> run(items: List<T>, action: (T) -> Unit): Result<T> {
    var left = items.map { it to null as Throwable? }
    while (left.isNotEmpty()) {
      val failed = left.mapNotNull { (item, _) -> runCatching { action(item) }.exceptionOrNull()?.let { item to it } }
      val stuck = failed.size == left.size
      left = failed
      if (stuck) break
    }
    return Result(items.size - left.size, left.map { (item, error) -> item to error!! })
  }

  /** Shows the errors of [result], if it has some. [name] gives the text of an item. */
  fun <T> showErrors(project: Project, result: Result<T>, title: String, name: (T) -> String) {
    if (result.failed.isEmpty()) return
    val errors = result.failed.map { (item, error) -> "${name(item)}: ${error.message ?: error.javaClass.simpleName}" }
    val text = if (result.done == 0 && errors.size == 1) result.failed.single().second.let { it.message ?: it.javaClass.simpleName }
               else DataBundle.message("bulk.failed", result.done, result.done + errors.size, list(errors))
    Messages.showErrorDialog(project, text, title)
  }

  private const val MAX_LINES = 10
}

/** The delete key of the tree. It runs the first of [actions] that can delete the selected rows. Each of them asks the user first. */
internal class DeleteRowsAction(private val tree: JTree, private val actions: List<AnAction>) : DumbAwareAction() {
  override fun getActionUpdateThread() = ActionUpdateThread.EDT

  override fun update(e: AnActionEvent) {
    // The speed search uses the same key to remove a letter.
    e.presentation.isEnabled = SpeedSearchSupply.getSupply(tree) == null && target(e) != null
  }

  override fun actionPerformed(e: AnActionEvent) {
    target(e)?.actionPerformed(e)
  }

  private fun target(e: AnActionEvent): AnAction? = actions.firstOrNull { action ->
    val event = e.withDataContext(e.dataContext).let { AnActionEvent.createEvent(it.dataContext, action.templatePresentation.clone(), it.place, it.uiKind, it.inputEvent) }
    action.update(event)
    event.presentation.isEnabled && event.presentation.isVisible
  }
}
