package dev.restudio.go.lsp

import com.google.gson.Gson
import com.intellij.openapi.project.Project
import com.redhat.devtools.lsp4ij.LanguageServerManager
import com.redhat.devtools.lsp4ij.ServerStatus
import com.redhat.devtools.lsp4ij.client.LanguageClientImpl
import dev.restudio.go.settings.GoSettings
import org.eclipse.lsp4j.DidChangeConfigurationParams

/**
 * The client of gopls.
 *
 * gopls asks for its settings with `workspace/configuration` and the section `gopls`. LSP4IJ answers with the `gopls`
 * member of [createSettings]. The probe case `gopls-analyses` records this traffic.
 */
class GoplsLanguageClient(project: Project) : LanguageClientImpl(project) {
  override fun createSettings(): Any = settingsOf(GoSettings.getInstance(project))

  companion object {
    /** Returns the settings object for [settings]: `{"gopls": {...}}`. */
    fun settingsOf(settings: GoSettings): Any = Gson().toJsonTree(mapOf("gopls" to settings.goplsSettings()))

    /**
     * Tells a running gopls that the settings changed. gopls then asks for the settings again and analyzes the open
     * packages again. The function does not start gopls.
     */
    fun settingsChanged(project: Project) {
      val manager = LanguageServerManager.getInstance(project)
      if (manager.getServerStatus(GoplsServerFactory.SERVER_ID) != ServerStatus.started) return
      manager.getLanguageServer(GoplsServerFactory.SERVER_ID).thenAccept { item ->
        item?.workspaceService?.didChangeConfiguration(DidChangeConfigurationParams(settingsOf(GoSettings.getInstance(project))))
      }
    }
  }
}
