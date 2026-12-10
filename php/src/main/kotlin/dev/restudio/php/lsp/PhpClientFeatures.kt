package dev.restudio.php.lsp

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dev.restudio.core.lsp.RenameWarnings
import dev.restudio.core.lsp.TracingClientFeatures
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import dev.restudio.php.docker.ContainerUris
import dev.restudio.php.docker.PhpDocker
import dev.restudio.php.docker.PhpDockerTarget
import dev.restudio.php.docker.fileUri
import dev.restudio.php.settings.IntelephenseLicence
import dev.restudio.php.settings.PhpLanguageServer
import dev.restudio.php.settings.PhpSettings
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.WorkspaceFolder
import org.eclipse.lsp4j.TextDocumentPositionParams
import org.eclipse.lsp4j.jsonrpc.messages.Message
import org.eclipse.lsp4j.jsonrpc.messages.NotificationMessage
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage
import org.eclipse.lsp4j.jsonrpc.messages.ResponseMessage
import java.net.URI

/**
 * The client features of the PHP language server.
 *
 * The core check ([dev.restudio.core.lsp.ServerEdits]) blocks a rename that changes files in `vendor/`, for example
 * Phpactor renames `Str::uuid` also in the Laravel sources. The rename preview shows the calls in the Blade templates
 * that the server does not change ([BladeUsages]).
 *
 * When Phpactor runs in a Docker container ([PhpDocker]), the class also maps the file URIs. The server gets the
 * container paths, and the IDE gets the host paths back.
 */
class PhpClientFeatures : TracingClientFeatures() {
  private val dockerTarget: PhpDockerTarget? by lazy { PhpDocker.target(project) }

  override fun getFileUri(file: VirtualFile): URI? =
    dockerTarget?.containerUri(file.path) ?: super.getFileUri(file)

  override fun findFileByUri(fileUri: String): VirtualFile? {
    val hostPath = dockerTarget?.hostPath(fileUri) ?: return super.findFileByUri(fileUri)
    return LocalFileSystem.getInstance().findFileByPath(hostPath)
  }

  override fun renameWarnings(params: RenameParams): RenameWarnings? = BladeUsages(project, ::findFileByUri).find(params)

  override fun initializeParams(initializeParams: InitializeParams) {
    super.initializeParams(initializeParams)
    if (PhpSettings.getInstance().languageServer == PhpLanguageServer.INTELEPHENSE) {
      initializeParams.initializationOptions = IntelephenseLicence.initializationOptions(initializeParams.initializationOptions, IntelephenseLicence.get())
    }
    if (PhpSettings.getInstance().languageServer == PhpLanguageServer.PHPACTOR) {
      initializeParams.initializationOptions = phpactorOptions(initializeParams.initializationOptions, PhpSettings.getInstance().ignoredDiagnosticCodes)
    }
    val target = dockerTarget ?: return
    val rootUri = fileUri(target.containerRoot).toString()
    initializeParams.rootUri = rootUri
    @Suppress("DEPRECATION")
    initializeParams.rootPath = target.containerRoot
    // The workspace folders come with the host URIs. A folder outside the project stays as it is.
    initializeParams.workspaceFolders = initializeParams.workspaceFolders?.map { folder ->
      val hostPath = runCatching { URI(folder.uri).path }.getOrNull()
      WorkspaceFolder(hostPath?.let(target::containerUri)?.toString() ?: folder.uri, folder.name)
    }
  }

  override fun filterMessage(message: Message): Message {
    val definition = (message as? RequestMessage)?.takeIf { it.method == DEFINITION }?.params as? TextDocumentPositionParams
    val hostUri = definition?.textDocument?.uri
    // The filter sees the messages in both directions. The server sends only container URIs, so the change does nothing there.
    dockerTarget?.let { target ->
      when (message) {
        is RequestMessage -> ContainerUris.toContainer(message.params, target)
        is NotificationMessage -> ContainerUris.toContainer(message.params, target)
      }
    }
    when (message) {
      is RequestMessage -> if (message.method == DEFINITION && definition != null && hostUri != null) {
        PhpDeclarations.getInstance(project).request(message.id, hostUri, definition.textDocument.uri, definition.position)
      }
      is ResponseMessage -> PhpDeclarations.getInstance(project).response(message.id, message.result)
    }
    return message
  }

  companion object {
    const val NOTIFICATION_GROUP: String = "ReStudio PHP"

    /**
     * Adds `language_server.diagnostic_ignore_codes` to the Phpactor initialization options. Phpactor reads its
     * configuration from these options; it does not send `workspace/configuration`. With
     * `["worse.undefined_variable"]` Phpactor 2026.10.07.0 reports only the other diagnostic of the file
     * (LSP probe, cases phpactor-closed and phpactor-ignore-codes).
     */
    fun phpactorOptions(options: Any?, ignoredCodes: List<String>): Any? {
      if (ignoredCodes.isEmpty()) return options
      val json = when (options) {
        null -> JsonObject()
        is JsonObject -> options
        else -> Gson().toJsonTree(options) as? JsonObject ?: return options
      }
      json.add(IGNORE_CODES, JsonArray().apply { ignoredCodes.forEach(::add) })
      return json
    }

    private const val IGNORE_CODES = "language_server.diagnostic_ignore_codes"
    private const val DEFINITION = "textDocument/definition"
  }
}
