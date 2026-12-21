package dev.restudio.core.update

import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity

/** Starts the periodic check of the ReStudio plugin updates when the first project opens. */
class PluginUpdateActivity : ProjectActivity {
  override suspend fun execute(project: Project) = PluginUpdateService.getInstance().start()
}
