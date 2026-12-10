package dev.restudio.core.lsp.diagnostics

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import com.redhat.devtools.lsp4ij.LanguageServerManager
import com.redhat.devtools.lsp4ij.ServerStatus
import com.redhat.devtools.lsp4ij.client.features.FileUriSupport
import com.redhat.devtools.lsp4ij.client.features.LSPClientFeatures
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.RegistrationParams
import org.eclipse.lsp4j.WorkspaceDiagnosticParams
import org.eclipse.lsp4j.WorkspaceDiagnosticReport
import org.eclipse.lsp4j.jsonrpc.messages.Message
import org.eclipse.lsp4j.jsonrpc.messages.NotificationMessage
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage
import org.eclipse.lsp4j.jsonrpc.messages.ResponseMessage
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Collects the diagnostics of one language server for the files that are not open and gives them to
 * [LanguageServerProblems].
 *
 * The bridge reads the messages between the IDE and the server ([onMessage]); it does not change them.
 * - `textDocument/publishDiagnostics`: the pushed diagnostics of all the files.
 * - `workspace/diagnostic`: LSP4IJ 0.21 does not send this request, so the bridge sends it for each provider with
 *   `workspaceDiagnostics` (in the server capabilities or in `client/registerCapability`). It sends it again after
 *   `workspace/diagnostic/refresh` and after a change, save or close of a document.
 *
 * Recorded with the LSP probe (cases `*-closed`):
 * - Roslyn LS 5.13 registers the providers `WorkspaceDocumentsAndProject`, `enc` and `HotReloadDiagnostics`. With
 *   `dotnet_compiler_diagnostics_scope` = `fullSolution` the first request gives all the documents of the solution (47 in
 *   testdata/dotnet, about 11 s after the load). The next request with the result IDs waits until a document changes
 *   (long poll). With `openFiles` (the default of the server) the server answers at once with no document.
 * - gopls pushes the type errors of the closed files of the workspace. vtsls pushes for closed files only with
 *   `typescript.tsserver.experimental.enableProjectDiagnostics`. Phpactor sends nothing for closed files.
 */
class DiagnosticsBridge(private val server: Server) {
  constructor(features: LSPClientFeatures) : this(FeaturesServer(features))

  /** The language server of the bridge. The values are `null` before LSP4IJ starts the server. */
  interface Server {
    val project: Project?
    val id: String?
    val name: String?
    fun findFile(uri: String): VirtualFile?
  }

  private class FeaturesServer(private val features: LSPClientFeatures) : Server {
    override val project: Project? get() = runCatching { features.project }.getOrNull()
    override val id: String? get() = runCatching { features.serverDefinition.id }.getOrNull()
    override val name: String? get() = runCatching { features.serverDefinition.displayName }.getOrNull()
    override fun findFile(uri: String): VirtualFile? = FileUriSupport.findFileByUri(uri, features)
  }

  private val diagnostics = ServerDiagnostics()
  private val pulls = ConcurrentHashMap<String, Pull>()

  /** The state of the `workspace/diagnostic` requests of one provider. */
  private inner class Pull(val identifier: String?) {
    var scheduled = false
    var running: CompletableFuture<*>? = null
    var again = false
  }

  /** Reads one message. It runs on the threads of the connection, so it must be fast. */
  fun onMessage(message: Message) {
    try {
      when (message) {
        is NotificationMessage -> onNotification(message)
        is RequestMessage -> onRequest(message)
        is ResponseMessage -> (message.result as? InitializeResult)?.capabilities?.diagnosticProvider?.let { provider ->
          if (provider.isWorkspaceDiagnostics) addProvider(provider.identifier)
        }
      }
    }
    catch (e: RuntimeException) {
      LOG.warn("Cannot read the diagnostics message ${message.javaClass.simpleName}", e)
    }
  }

  /** Removes all the diagnostics of the server and stops the requests, for example when the server starts again. */
  fun reset() {
    for (pull in pulls.values) synchronized(pull) { pull.running?.cancel(true) }
    pulls.clear()
    diagnostics.clear()
    problems()?.clear(serverId() ?: return)
  }

  private fun onNotification(message: NotificationMessage) {
    when (message.method) {
      PUBLISH_DIAGNOSTICS -> {
        val params = message.params as? PublishDiagnosticsParams ?: return
        show(diagnostics.publish(params.uri, params.diagnostics.orEmpty()))
      }
      "textDocument/didOpen", "textDocument/didChange", "textDocument/didSave", "textDocument/didClose", "workspace/didChangeWatchedFiles" ->
        scheduleAll(CHANGE_DELAY_MS)
      "exit" -> reset()
    }
  }

  private fun onRequest(message: RequestMessage) {
    when (message.method) {
      "client/registerCapability" -> {
        val params = message.params as? RegistrationParams ?: return
        for (registration in params.registrations.orEmpty()) {
          if (registration.method != DOCUMENT_DIAGNOSTIC) continue
          val options = jsonOf(registration.registerOptions) ?: continue
          if (options.get("workspaceDiagnostics")?.takeIf { it.isJsonPrimitive }?.asBoolean != true) continue
          addProvider(options.get("identifier")?.takeIf { it.isJsonPrimitive }?.asString)
        }
      }
      "workspace/diagnostic/refresh" -> scheduleAll(REFRESH_DELAY_MS)
      "shutdown" -> reset()
    }
  }

  private fun addProvider(identifier: String?) {
    pulls.putIfAbsent(identifier ?: NO_IDENTIFIER, Pull(identifier))
    schedule(pulls.getValue(identifier ?: NO_IDENTIFIER), REFRESH_DELAY_MS)
  }

  private fun scheduleAll(delayMs: Long) {
    for (pull in pulls.values) schedule(pull, delayMs)
  }

  private fun schedule(pull: Pull, delayMs: Long) {
    synchronized(pull) {
      if (pull.running != null) {
        pull.again = true
        return
      }
      if (pull.scheduled) return
      pull.scheduled = true
    }
    AppExecutorUtil.getAppScheduledExecutorService().schedule({ run(pull) }, delayMs, TimeUnit.MILLISECONDS)
  }

  private fun run(pull: Pull) {
    val placeholder = CompletableFuture<Any?>()
    synchronized(pull) {
      pull.scheduled = false
      if (pull.running != null) {
        pull.again = true
        return
      }
      pull.running = placeholder
    }
    val request = send(pull)
    if (request == null) {
      synchronized(pull) { pull.running = null }
      return
    }
    synchronized(pull) { pull.running = request }
    request.whenComplete { report, error ->
      if (report != null) show(diagnostics.applyReport(pull.identifier, report))
      else if (error != null) LOG.debug("workspace/diagnostic ${pull.identifier} of ${serverId()} failed", error)
      val again = synchronized(pull) {
        pull.running = null
        pull.again.also { pull.again = false }
      }
      // A server that waits for a change (Roslyn LS) answers with the changed documents. The next request then waits
      // for the next change. A server that answers at once with no document gets the next request after a change only.
      if ((again || !report?.items.isNullOrEmpty()) && pulls[pull.identifier ?: NO_IDENTIFIER] === pull) schedule(pull, CHANGE_DELAY_MS)
    }
  }

  /** Sends `workspace/diagnostic` for [pull], or returns `null` when the server does not run. */
  private fun send(pull: Pull): CompletableFuture<WorkspaceDiagnosticReport?>? {
    if (pulls[pull.identifier ?: NO_IDENTIFIER] !== pull) return null
    val project = project() ?: return null
    val serverId = serverId() ?: return null
    val manager = LanguageServerManager.getInstance(project)
    when (manager.getServerStatus(serverId)) {
      ServerStatus.started -> {}
      // The registration comes before the end of the start. Try again later.
      ServerStatus.starting -> {
        AppExecutorUtil.getAppScheduledExecutorService().schedule({ schedule(pull, 0) }, REFRESH_DELAY_MS, TimeUnit.MILLISECONDS)
        return null
      }
      else -> return null
    }
    val params = WorkspaceDiagnosticParams(diagnostics.previousResultIds(pull.identifier))
    pull.identifier?.let { params.identifier = it }
    return manager.getLanguageServer(serverId).thenCompose { item ->
      item?.workspaceService?.diagnostic(params) ?: CompletableFuture.completedFuture(null)
    }
  }

  private fun show(uris: Set<String>) {
    if (uris.isEmpty()) return
    val problems = problems() ?: return
    val serverId = serverId() ?: return
    val serverName = server.name ?: serverId
    for (uri in uris) {
      val file = server.findFile(uri) ?: continue
      problems.update(serverId, serverName, file, diagnostics.diagnostics(uri))
    }
  }

  private fun project(): Project? = server.project?.takeUnless { it.isDisposed }

  private fun problems(): LanguageServerProblems? = project()?.let(LanguageServerProblems::getInstance)

  private fun serverId(): String? = server.id

  private companion object {
    val LOG = logger<DiagnosticsBridge>()
    val GSON = Gson()
    const val PUBLISH_DIAGNOSTICS = "textDocument/publishDiagnostics"
    const val DOCUMENT_DIAGNOSTIC = "textDocument/diagnostic"
    const val NO_IDENTIFIER = ""
    const val REFRESH_DELAY_MS = 1500L
    const val CHANGE_DELAY_MS = 1000L

    fun jsonOf(value: Any?): JsonObject? = when (value) {
      null -> null
      is JsonObject -> value
      is JsonElement -> null
      else -> GSON.toJsonTree(value) as? JsonObject
    }
  }
}
