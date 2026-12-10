package dev.restudio.go.lsp

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.redhat.devtools.lsp4ij.LanguageServerFactory
import com.redhat.devtools.lsp4ij.client.LanguageClientImpl
import com.redhat.devtools.lsp4ij.client.features.LSPClientFeatures
import com.redhat.devtools.lsp4ij.server.OSProcessStreamConnectionProvider
import com.redhat.devtools.lsp4ij.server.StreamConnectionProvider
import dev.restudio.core.lsp.ManagedServers
import dev.restudio.core.sdk.ToolLocator
import dev.restudio.go.sdk.GoTools

/** Starts gopls for the project. gopls reads `go.mod` and `go.work` by itself. */
class GoplsServerFactory : LanguageServerFactory {
  override fun createConnectionProvider(project: Project): StreamConnectionProvider {
    val gopls = ManagedServers.require(project, GoTools.GOPLS, SERVER_ID).toString()
    val commandLine = GeneralCommandLine(gopls)
      .withEnvironment("PATH", ToolLocator.childPath())
    project.basePath?.let { commandLine.withWorkingDirectory(java.nio.file.Path.of(it)) }
    return GoplsConnectionProvider(commandLine)
  }

  override fun createLanguageClient(project: Project): LanguageClientImpl = GoplsLanguageClient(project)

  override fun createClientFeatures(): LSPClientFeatures = GoplsClientFeatures()

  companion object {
    /** The `id` of the `server` entry in `plugin.xml`. */
    const val SERVER_ID: String = "restudio.gopls"
  }
}

/**
 * Gives gopls the settings of [INITIALIZATION_OPTIONS] in `initialize`.
 *
 * gopls reads its settings from the initialization options first and then from `workspace/configuration`. A key that
 * the `workspace/configuration` answer does not contain keeps the value of the initialization options.
 */
class GoplsConnectionProvider(commandLine: GeneralCommandLine) : OSProcessStreamConnectionProvider(commandLine) {
  override fun getInitializationOptions(rootUri: VirtualFile?): Any = INITIALIZATION_OPTIONS

  companion object {
    /**
     * `completeUnimported` adds the packages that the file does not import, and their members, to the completion
     * list. Each such item has an `additionalTextEdits` entry that adds the import. gopls v0.24.0 has `true` as the
     * default, but the client sets it so that a change of the default does not remove these items (LSP probe, cases
     * gopls-unimported, and the same case with `false`: no item).
     */
    val INITIALIZATION_OPTIONS: Map<String, Any> = mapOf("completeUnimported" to true)
  }
}
