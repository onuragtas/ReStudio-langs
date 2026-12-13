package dev.restudio.data.console

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindowManager
import dev.restudio.data.DataBundle
import dev.restudio.data.ui.DataExplorer

/** What the console does with the tree after a statement that changes the schema. */
enum class DdlRefresh { ASK, ALWAYS, NEVER }

/** The console settings of the IDE. They apply to each console. */
object ConsoleSettings {
  private const val POLICY = "restudio.data.script.policy"
  private const val COMMIT_EVERY = "restudio.data.script.commitEvery"
  private const val DDL_REFRESH = "restudio.data.ddl.refresh"

  private val properties: PropertiesComponent get() = PropertiesComponent.getInstance()

  var errorPolicy: ErrorPolicy
    get() = properties.getValue(POLICY)?.let { name -> ErrorPolicy.entries.firstOrNull { it.name == name } } ?: ErrorPolicy.STOP_ROLLBACK
    set(value) = properties.setValue(POLICY, value.name)

  /** The script commits after this number of statements. 0 commits only at the end. */
  var commitEvery: Int
    get() = properties.getInt(COMMIT_EVERY, 0)
    set(value) = properties.setValue(COMMIT_EVERY, value, 0)

  var ddlRefresh: DdlRefresh
    get() = properties.getValue(DDL_REFRESH)?.let { name -> DdlRefresh.entries.firstOrNull { it.name == name } } ?: DdlRefresh.ASK
    set(value) = properties.setValue(DDL_REFRESH, value.name)

  /**
   * Refreshes the tree of the connection [connectionId] after a schema change, as [ddlRefresh] says. Only a connection
   * that is open in the tree needs it; a closed connection reads its rows on its next expand. Call it on the EDT.
   */
  fun afterSchemaChange(project: Project, connectionId: String) {
    val mode = ddlRefresh
    if (mode == DdlRefresh.NEVER) return
    val explorer = ToolWindowManager.getInstance(project).getToolWindow("Databases")?.contentManager?.contents
      ?.firstNotNullOfOrNull { it.component as? DataExplorer } ?: return
    if (!explorer.isConnectionLoaded(connectionId)) return
    if (mode == DdlRefresh.ASK) {
      val answer = Messages.showDialog(
        project,
        DataBundle.message("ddl.refresh.question"),
        DataBundle.message("ddl.refresh.title"),
        arrayOf(DataBundle.message("ddl.refresh.yes"), DataBundle.message("ddl.refresh.always"), DataBundle.message("ddl.refresh.no")),
        0,
        Messages.getQuestionIcon(),
      )
      when (answer) {
        0 -> Unit
        1 -> ddlRefresh = DdlRefresh.ALWAYS
        else -> return
      }
    }
    explorer.refreshConnection(connectionId)
  }
}
