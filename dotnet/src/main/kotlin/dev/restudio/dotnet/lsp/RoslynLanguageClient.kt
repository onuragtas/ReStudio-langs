package dev.restudio.dotnet.lsp

import com.intellij.openapi.vfs.LocalFileSystem
import org.eclipse.lsp4j.ProgressParams
import org.eclipse.lsp4j.WorkDoneProgressBegin
import org.eclipse.lsp4j.WorkDoneProgressEnd
import org.eclipse.lsp4j.jsonrpc.messages.Either
import java.util.concurrent.ConcurrentHashMap
import com.google.gson.JsonObject
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.redhat.devtools.lsp4ij.LanguageServerManager
import com.redhat.devtools.lsp4ij.ServerStatus
import com.redhat.devtools.lsp4ij.client.LanguageClientImpl
import dev.restudio.dotnet.DotnetBundle
import dev.restudio.dotnet.run.DotnetBuildBeforeRunTaskProvider
import dev.restudio.dotnet.settings.DotnetSettings
import java.nio.file.Path
import org.eclipse.lsp4j.DidChangeConfigurationParams
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.MessageType
import org.eclipse.lsp4j.jsonrpc.services.JsonNotification

/**
 * Loads the solution into Roslyn LS and tells the user when a project does not load.
 *
 * Roslyn LS 5.13 shows the load and the `dotnet restore` steps as `$/progress`. LSP4IJ shows them in the status bar.
 * The server restores a project with missing packages by itself, because the client answers `true` for
 * `projects.dotnet_enable_automatic_restore`. It sends no restore request to the client
 * (LSP probe, case roslyn-solution-open on a copy without `obj` directories).
 * The server writes a load or restore failure as a `window/logMessage` of the type Error. The client collects
 * these messages until `workspace/projectInitializationComplete` and then shows them in one notification.
 */
class RoslynLanguageClient(project: Project) : LanguageClientImpl(project) {
  private val loadErrors = mutableListOf<String>()
  private var initialized = false

  /** The progress tokens of the restores that run. */
  private val restores = ConcurrentHashMap.newKeySet<Either<String, Int>>()

  override fun handleServerStatusChanged(serverStatus: ServerStatus) {
    super.handleServerStatusChanged(serverStatus)
    if (serverStatus != ServerStatus.started) return
    synchronized(loadErrors) {
      loadErrors.clear()
      initialized = false
    }
    val basePath = project.basePath ?: return
    val server = languageServer as? RoslynLanguageServer ?: return
    ApplicationManager.getApplication().executeOnPooledThread {
      when (val workspace = RoslynWorkspace.find(Path.of(basePath))) {
        is RoslynWorkspace.Solution -> server.openSolution(SolutionOpenParams(workspace.file.toUri().toString()))
        is RoslynWorkspace.Projects -> server.openProjects(ProjectOpenParams(workspace.files.map { it.toUri().toString() }))
        null -> LOG.info("No solution and no project under $basePath. Roslyn LS loads no project.")
      }
    }
  }

  override fun findSettings(section: String?): Any? =
    fixedSetting(section) ?: diagnosticSetting(section, DotnetSettings.getInstanceOrNull()) ?: super.findSettings(section)

  override fun logMessage(message: MessageParams) {
    super.logMessage(message)
    if (message.type != MessageType.Error || !isProjectMessage(message.message)) return
    val text = message.message.substringAfter("] [LanguageServerProjectSystem] ", message.message)
    val showNow = synchronized(loadErrors) {
      if (initialized) true
      else {
        if (loadErrors.size < MAX_ERRORS) loadErrors += text
        false
      }
    }
    if (showNow) notifyErrors(listOf(text))
  }

  /**
   * Reads the new files after the server restored the packages. The server loads a project again when the client tells
   * it about `obj/project.assets.json`. Without this, the types of the packages stay errors until the IDE reads the files.
   */
  override fun notifyProgress(params: ProgressParams) {
    super.notifyProgress(params)
    when (val value = params.value?.takeIf { it.isLeft }?.left) {
      is WorkDoneProgressBegin -> if (value.title == RESTORE_TITLE) restores += params.token
      is WorkDoneProgressEnd -> if (restores.remove(params.token)) {
        val basePath = project.basePath ?: return
        LocalFileSystem.getInstance().refreshNioFiles(listOf(Path.of(basePath)), true, true, null)
      }
    }
  }

  /** Roslyn LS sends this notification when it has loaded all the projects of the first `solution/open` or `project/open`. */
  @JsonNotification("workspace/projectInitializationComplete")
  fun projectInitializationComplete() {
    val errors = synchronized(loadErrors) {
      initialized = true
      loadErrors.toList().also { loadErrors.clear() }
    }
    if (errors.isNotEmpty()) notifyErrors(errors)
  }

  private fun notifyErrors(errors: List<String>) {
    if (project.isDisposed) return
    NotificationGroupManager.getInstance().getNotificationGroup(DotnetBuildBeforeRunTaskProvider.NOTIFICATION_GROUP)
      .createNotification(DotnetBundle.message("roslyn.load.failed"), errors.joinToString("<br>") { escape(it) }, NotificationType.WARNING)
      .notify(project)
  }

  private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

  companion object {
    private val LOG = logger<RoslynLanguageClient>()
    private const val MAX_ERRORS = 10
    private const val RESTORE_TITLE = "Restore"

    /**
     * The `workspace/configuration` answers that the client sets, by section.
     *
     * `dotnet_show_completion_items_from_unimported_namespaces` adds the types of the namespaces without a `using`
     * to the completion list. The resolved item adds the `using` (LSP probe, case roslyn-unimported). Roslyn LS 5.13
     * shows these items also without an answer, but not with `false`. The client sets `true` so that a change of the
     * default does not remove them.
     */
    private val FIXED_SETTINGS: Map<String, Any> = mapOf(
      "projects.dotnet_enable_automatic_restore" to true,
      "csharp|completion.dotnet_show_completion_items_from_unimported_namespaces" to true,
      "visual_basic|completion.dotnet_show_completion_items_from_unimported_namespaces" to true,
    )

    /** The answer of the client for [section], or `null` when the client has no fixed value for it. */
    fun fixedSetting(section: String?): Any? = FIXED_SETTINGS[section]

    /**
     * The answer for the diagnostics scopes of [settings]: `openFiles`, `fullSolution` or `none`. Roslyn LS 5.13 asks
     * for these sections for C# and for Visual Basic (LSP probe, case roslyn-closed-full).
     */
    fun diagnosticSetting(section: String?, settings: DotnetSettings?): Any? {
      if (settings == null || section == null) return null
      val language = section.substringBefore('|')
      if (language != "csharp" && language != "visual_basic") return null
      return when (section.substringAfter('|')) {
        "background_analysis.dotnet_compiler_diagnostics_scope" -> settings.compilerDiagnosticsScope.value
        "background_analysis.dotnet_analyzer_diagnostics_scope" -> settings.analyzerDiagnosticsScope.value
        else -> null
      }
    }

    /**
     * Tells each running Roslyn LS that the settings changed. The server then asks for them again with
     * `workspace/configuration`. The function does not start a server.
     */
    fun settingsChanged() {
      for (project in ProjectManager.getInstance().openProjects) {
        val manager = LanguageServerManager.getInstance(project)
        if (manager.getServerStatus(RoslynServerFactory.SERVER_ID) != ServerStatus.started) continue
        manager.getLanguageServer(RoslynServerFactory.SERVER_ID).thenAccept { item ->
          item?.workspaceService?.didChangeConfiguration(DidChangeConfigurationParams(JsonObject()))
        }
      }
    }

    /** The server puts the name of the request and of the component before the text: `[solution/open] [LanguageServerProjectSystem] ...`. */
    private fun isProjectMessage(text: String): Boolean =
      text.startsWith("[solution/open]") || text.startsWith("[project/open]") || text.contains("[LanguageServerProjectSystem]")
  }
}
