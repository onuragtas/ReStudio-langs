package dev.restudio.data.ui

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.wm.ToolWindowAnchor
import com.intellij.openapi.wm.ToolWindowManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Moves the "Databases" tool window to the right side once in each project, as in the JetBrains IDEs. The plugin
 * placed it on the left before. The IDE keeps the place of a tool window in the project, so the new default of the
 * plugin descriptor does not move it in a project that the user opened before. After the move, the user can put the
 * window back on the left, and it stays there.
 */
class DatabasesPlacement : ProjectActivity {
  override suspend fun execute(project: Project) {
    withContext(Dispatchers.EDT) { move(project) }
  }

  companion object {
    const val KEY = "restudio.data.databases.right"

    /** Moves the window and gives true when it was on the left. Call it on the EDT. */
    fun move(project: Project): Boolean {
      val window = ToolWindowManager.getInstance(project).getToolWindow("Databases")
      return move(PropertiesComponent.getInstance(project), window?.anchor) { window?.setAnchor(ToolWindowAnchor.RIGHT, null) }
    }

    /**
     * The rule of [move]: a window on the left goes to the right once. A null [anchor] is a window that is not
     * registered yet, so the next start tries again.
     */
    fun move(properties: PropertiesComponent, anchor: ToolWindowAnchor?, toRight: () -> Unit): Boolean {
      if (properties.getBoolean(KEY) || anchor == null) return false
      val left = anchor == ToolWindowAnchor.LEFT
      if (left) toRight()
      properties.setValue(KEY, true)
      return left
    }
  }
}
