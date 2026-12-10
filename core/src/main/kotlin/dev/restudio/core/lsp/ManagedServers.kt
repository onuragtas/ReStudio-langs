package dev.restudio.core.lsp

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.redhat.devtools.lsp4ij.LanguageServerManager
import com.redhat.devtools.lsp4ij.server.CannotStartServerException
import dev.restudio.core.CoreBundle
import dev.restudio.core.sdk.Tool
import dev.restudio.core.sdk.install.ToolInstaller
import java.nio.file.Path

/** Finds the executable of a language server and installs its pinned version on first use. */
object ManagedServers {
  /**
   * Returns the path of [tool], as [ToolInstaller.findOrInstall] does.
   *
   * When the tool is missing, the install starts in the background.
   * After the install, the LSP4IJ server [serverId] restarts with the new executable.
   */
  fun find(project: Project, tool: Tool, serverId: String): Path? =
    ToolInstaller.findOrInstall(project, tool) { restart(project, serverId) }

  /**
   * Returns the path of [tool], as [find] does. When the tool is missing, it stops the server start.
   *
   * The server does not start with a bare command name, because a command that is not on the PATH only gives errors.
   * When the install is possible, the server starts after the install.
   */
  fun require(project: Project, tool: Tool, serverId: String): Path =
    find(project, tool, serverId) ?: throw CannotStartServerException(
      if (ToolInstaller.installerOf(tool) != null) CoreBundle.message("server.waits.for.install", tool.displayName)
      else CoreBundle.message("tool.missing", tool.displayName),
      null,
    )

  /** Stops and starts the LSP4IJ server [serverId] in a background thread. */
  fun restart(project: Project, serverId: String) {
    ApplicationManager.getApplication().executeOnPooledThread {
      if (project.isDisposed) return@executeOnPooledThread
      val manager = LanguageServerManager.getInstance(project)
      manager.stop(serverId)
      // An earlier start without the tool can leave the server in the error state. Thus the start is forced.
      manager.start(serverId, LanguageServerManager.StartOptions().setForceStart(true).setWillEnable(true))
    }
  }
}
