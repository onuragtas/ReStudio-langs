package dev.restudio.data.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import dev.restudio.data.model.DataConnections
import dev.restudio.data.search.IndexedObject

/** Opens a search result of the "Database" tab of Search Everywhere. */
object DataObjectNavigation {
  const val TOOL_WINDOW_ID = "Databases"

  /**
   * Opens [item] of [connectionId] as a double-click in the tree does. A table, a view, a collection or a key opens in
   * its editor, and the tree selects it when the tool window is visible. A schema or a key group has no editor, so the
   * tool window opens and selects it.
   */
  fun navigate(project: Project, connectionId: String, item: IndexedObject) {
    val config = DataConnections.getInstance().find(connectionId) ?: return
    val window = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)
    val steps = item.trail + item.node
    if (item.node.kind in OPENABLE) {
      openDataNode(project, config, item.node, preview = true)
      if (window != null && window.isVisible) explorer(window)?.reveal(connectionId, steps)
    }
    else {
      window?.activate { explorer(window)?.reveal(connectionId, steps) }
    }
  }

  private fun explorer(window: ToolWindow): DataExplorer? =
    window.contentManager.contents.firstNotNullOfOrNull { it.component as? DataExplorer }
}
