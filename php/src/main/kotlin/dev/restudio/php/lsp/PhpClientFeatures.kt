package dev.restudio.php.lsp

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dev.restudio.core.lsp.RenameWarnings
import dev.restudio.core.lsp.TracingClientFeatures
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import dev.restudio.php.docker.ContainerUris
import dev.restudio.php.docker.PhpDocker
import dev.restudio.php.docker.PhpDockerTarget
import dev.restudio.php.include.IncludedVariables
import dev.restudio.php.laravel.LaravelIdeHelper
import dev.restudio.php.docker.fileUri
import dev.restudio.php.settings.IntelephenseLicence
import dev.restudio.php.settings.PhpLanguageServer
import dev.restudio.php.settings.PhpSettings
import dev.restudio.php.stubs.PhpExtraStubs
import com.intellij.util.concurrency.AppExecutorUtil
import com.redhat.devtools.lsp4ij.LanguageServerManager
import com.redhat.devtools.lsp4ij.ServerStatus
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidSaveTextDocumentParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.jsonrpc.Launcher
import org.eclipse.lsp4j.services.LanguageServer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.eclipse.lsp4j.WorkspaceFolder
import org.eclipse.lsp4j.jsonrpc.messages.Message
import org.eclipse.lsp4j.jsonrpc.messages.NotificationMessage
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage
import java.net.URI
import java.nio.file.Path

/**
 * The client features of the PHP language server.
 *
 * The core check ([dev.restudio.core.lsp.ServerEdits]) blocks a rename that changes files in `vendor/`, for example
 * Phpactor renames `Str::uuid` also in the Laravel sources. The rename preview shows the calls in the Blade templates
 * that the server does not change ([BladeUsages]).
 *
 * When Phpactor runs in a Docker container ([PhpDocker]), the class also maps the file URIs. The server gets the
 * container paths, and the IDE gets the host paths back.
 *
 * For Phpactor, [PhpactorRelint] gets the diagnostics again for the open files whose lint Phpactor discarded. In a
 * Laravel project, Phpactor does not report `worse.missing_member` ([PhpSettings.laravelIgnoreMissingMember]).
 *
 * An included file gets the variables of the file that includes it ([IncludedVariables]).
 */
class PhpClientFeatures : TracingClientFeatures() {
  private val dockerTarget: PhpDockerTarget? by lazy { PhpDocker.target(project) }

  /** Gets new diagnostics for the documents whose Phpactor lint is lost. It is `null` for Intelephense. */
  @Volatile
  private var relint: PhpactorRelint? = null
  private val relintScheduled = AtomicBoolean(false)

  /** Gives the server the variables that the open files get from their includers. */
  @Volatile
  private var includedVariables: IncludedVariables? = null

  override fun <S : LanguageServer> createLauncherBuilder(): Launcher.Builder<S> {
    relint = if (PhpSettings.getInstance().languageServer == PhpLanguageServer.PHPACTOR) PhpactorRelint() else null
    includedVariables?.let(Disposer::dispose)
    includedVariables = IncludedVariables(project, { path -> (dockerTarget?.containerUri(path) ?: fileUri(path)).toString() }, ::sendChange)
    return super.createLauncherBuilder()
  }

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
      val settings = PhpSettings.getInstance()
      val laravel = settings.laravelIgnoreMissingMember && runReadActionBlocking {
        !project.isDisposed && ProjectRootManager.getInstance(project).contentRoots.any(LaravelIdeHelper::isLaravelRoot)
      }
      initializeParams.initializationOptions = phpactorOptions(initializeParams.initializationOptions, ignoredCodes(settings.ignoredDiagnosticCodes, laravel))
      phpactorStubs()?.let { initializeParams.initializationOptions = PhpExtraStubs.phpactorOptions(initializeParams.initializationOptions, it) }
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

  /** The folder of [PhpExtraStubs] for Phpactor: on this computer, or a copy in the Docker container. */
  private fun phpactorStubs(): String? {
    val root = project.basePath?.let { Path.of(it) } ?: return null
    if (PhpExtraStubs.hasOwnPhpactorStubs(root)) return null
    val directory = PhpExtraStubs.directory(root) ?: return null
    val target = dockerTarget ?: return directory.toString()
    // Docker puts the folder into /tmp. A second copy replaces its files.
    return if (PhpDocker.copy(target, directory, "/tmp") == null) "/tmp/${PhpExtraStubs.DIRECTORY_NAME}" else null
  }

  private fun sendChange(params: DidChangeTextDocumentParams) {
    val manager = LanguageServerManager.getInstance(project)
    if (manager.getServerStatus(PhpServerFactory.SERVER_ID) != ServerStatus.started) return
    manager.getLanguageServer(PhpServerFactory.SERVER_ID).thenAccept { item -> item?.textDocumentService?.didChange(params) }
  }

  override fun filterMessage(message: Message): Message {
    // This comes first: it needs the host URIs of the messages to the server.
    includedVariables?.onMessage(message)
    // The filter sees the messages in both directions. The server sends only container URIs, so the change does nothing there.
    dockerTarget?.let { target ->
      when (message) {
        is RequestMessage -> ContainerUris.toContainer(message.params, target)
        is NotificationMessage -> ContainerUris.toContainer(message.params, target)
      }
    }
    val relint = relint
    if (relint != null && relint.observe(message)) scheduleRelint(relint)
    return message
  }

  private fun scheduleRelint(relint: PhpactorRelint) {
    if (!relintScheduled.compareAndSet(false, true)) return
    AppExecutorUtil.getAppScheduledExecutorService().schedule({ runRelint(relint) }, RELINT_POLL_MS, TimeUnit.MILLISECONDS)
  }

  private fun runRelint(relint: PhpactorRelint) {
    relintScheduled.set(false)
    // The server started again: the new start has its own instance.
    if (relint !== this.relint || project.isDisposed) return
    val uri = relint.next()
    if (uri != null) {
      val manager = LanguageServerManager.getInstance(project)
      if (manager.getServerStatus(PhpServerFactory.SERVER_ID) != ServerStatus.started) return
      manager.getLanguageServer(PhpServerFactory.SERVER_ID).thenAccept { item ->
        item?.textDocumentService?.didSave(DidSaveTextDocumentParams(TextDocumentIdentifier(uri)))
      }
    }
    if (relint.hasQueue()) scheduleRelint(relint)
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

    /** The Phpactor code of a call to a method or property that Phpactor cannot find in the class. */
    const val MISSING_MEMBER: String = "worse.missing_member"

    /**
     * The codes that Phpactor does not report: [userCodes] from the settings, and [MISSING_MEMBER] when
     * [ignoreLaravelMagic] is `true` (a Laravel project and [PhpSettings.laravelIgnoreMissingMember]).
     */
    fun ignoredCodes(userCodes: List<String>, ignoreLaravelMagic: Boolean): List<String> =
      if (ignoreLaravelMagic) (userCodes + MISSING_MEMBER).distinct() else userCodes

    private const val IGNORE_CODES = "language_server.diagnostic_ignore_codes"
    private const val RELINT_POLL_MS = 500L
  }
}
