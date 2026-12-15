package dev.restudio.web.lsp

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.debug
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Key
import com.redhat.devtools.lsp4ij.LanguageServerManager
import com.redhat.devtools.lsp4ij.LanguageServiceAccessor
import com.redhat.devtools.lsp4ij.ServerStatus
import com.redhat.devtools.lsp4ij.client.LanguageClientImpl
import dev.restudio.core.lsp.ManagedServers
import dev.restudio.core.sdk.ToolLocator
import dev.restudio.web.settings.WebSettings
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.eclipse.lsp4j.DidChangeConfigurationParams
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.jsonrpc.services.JsonNotification
import org.eclipse.lsp4j.services.LanguageServer

/**
 * The bridge between the Vue language server and vtsls.
 *
 * Vue LS 3 does no TypeScript work itself. It sends `tsserver/request` with `[id, command, arguments]` and waits for
 * `tsserver/response` with `[id, body]`. vtsls runs the request with `@vue/typescript-plugin` loaded: the command
 * `typescript.tsserverRequest`. The LSP probe recorded the flow (tools/lsp-probe/vue-bridge.mjs).
 */
object VueBridge {
  const val VTSLS_SERVER_ID: String = "restudio.vtsls"

  /** The installation directory of Vue LS. vtsls resolves `@vue/typescript-plugin` from it. */
  fun vueLanguageServerDirectory(): Path? = ToolLocator.find("vue-language-server")?.toRealPath()?.parent?.parent

  /** The vtsls settings that load `@vue/typescript-plugin` into tsserver for `.vue` files, or `null` without Vue LS. */
  fun vtslsSettings(): JsonObject? {
    val location = vueLanguageServerDirectory() ?: return null
    val plugin = mapOf(
      "name" to "@vue/typescript-plugin",
      "location" to location.toString(),
      "languages" to listOf("vue"),
      "configNamespace" to "typescript",
      "enableForWorkspaceTypeScriptVersions" to true,
    )
    return Gson().toJsonTree(mapOf("vtsls" to mapOf("tsserver" to mapOf("globalPlugins" to listOf(plugin))))).asJsonObject
  }

  /** A request of Vue LS. The JSON-RPC library of Vue LS wraps the array in one more array. */
  data class Request(val id: JsonElement, val command: String, val arguments: JsonElement?)

  fun parseRequest(params: JsonElement): Request? {
    var array = params as? JsonArray ?: return null
    if (array.size() == 1 && array[0].isJsonArray) array = array[0].asJsonArray
    if (array.size() < 2) return null
    return Request(array[0], array[1].asString, array.get(2).takeIf { array.size() > 2 })
  }

  /**
   * The argument of [VueLanguageServer.tsserverResponse]: `[id, body]`.
   *
   * Vue LS reads the parameters `[[id, body]]`. lsp4j wraps the one argument of a notification in one more array,
   * so the argument has one level less. The raw traffic showed it: with `[[id, body]]` as the argument, the wire had
   * three levels, and Vue LS waited for ever.
   */
  fun response(id: JsonElement, body: JsonElement?): List<Any?> = listOf(id, body)

  /** The arguments of `typescript.tsserverRequest`, as the Vue extension of VS Code sends them. */
  fun executeCommand(request: Request): ExecuteCommandParams =
    ExecuteCommandParams("typescript.tsserverRequest", listOf(request.command, request.arguments, mapOf("isAsync" to true, "lowPriority" to true)))

  /** Returns the `body` of a tsserver answer. */
  fun body(result: Any?): JsonElement? = when (result) {
    is JsonObject -> result.get("body")
    null -> null
    else -> Gson().toJsonTree(result).takeIf { it.isJsonObject }?.asJsonObject?.get("body")
  }
}

/** The Vue LS messages outside the LSP standard. */
interface VueLanguageServer : LanguageServer {
  @JsonNotification("tsserver/response")
  fun tsserverResponse(params: List<Any?>)
}

/** Forwards the `tsserver/request` notifications of Vue LS to the vtsls of the project. */
class VueLanguageClient(project: Project) : LanguageClientImpl(project) {
  @JsonNotification("tsserver/request")
  fun tsserverRequest(params: JsonElement) {
    val request = VueBridge.parseRequest(params)
    if (request == null) {
      LOG.warn("Cannot read the Vue request $params")
      return
    }
    val start = System.nanoTime()
    LOG.debug { "Vue request ${request.id} ${request.command}" }
    vtsls()
      .thenCompose { server ->
        if (server == null) LOG.warn("No vtsls for the Vue request ${request.command}")
        server?.workspaceService?.executeCommand(VueBridge.executeCommand(request)) ?: CompletableFuture.completedFuture(null)
      }
      .exceptionally { error -> LOG.info("vtsls did not answer the Vue request ${request.command}", error); null }
      .thenAccept { result ->
        val body = VueBridge.body(result)
        LOG.debug { "Vue response ${request.id} ${request.command}: ${if (body == null) "no body" else "body"} after ${(System.nanoTime() - start) / 1_000_000} ms" }
        val server = languageServer as? VueLanguageServer
        if (server == null) LOG.warn("The Vue language server proxy is not a VueLanguageServer: $languageServer")
        server?.tsserverResponse(VueBridge.response(request.id, body))
      }
  }

  /** The started vtsls of the project. It starts with the first `.vue` or TypeScript file, so wait a short time for it. */
  private fun vtsls(): CompletableFuture<LanguageServer?> = CompletableFuture.supplyAsync {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(VTSLS_WAIT_SECONDS)
    while (System.nanoTime() < deadline) {
      val wrapper = LanguageServiceAccessor.getInstance(project).startedServers.firstOrNull { it.serverDefinition.id == VueBridge.VTSLS_SERVER_ID }
      if (wrapper != null) return@supplyAsync wrapper.initializedServer.get(VTSLS_WAIT_SECONDS, TimeUnit.SECONDS)
      Thread.sleep(200)
    }
    null
  }

  private companion object {
    const val VTSLS_WAIT_SECONDS = 30L
    val LOG = logger<VueLanguageClient>()
  }
}

/** Gives vtsls the settings of [VtslsLanguageClient.settings]. */
class VtslsLanguageClient(project: Project) : LanguageClientImpl(project) {
  override fun createSettings(): Any {
    val vue = VueBridge.vtslsSettings()
    if (vue == null) project.putUserData(STARTED_WITHOUT_VUE, true)
    val settings = settings(vue, WebSettings.getInstanceOrNull()?.projectDiagnostics ?: false)
    LOG.debug { "vtsls settings: $settings" }
    return settings
  }

  companion object {
    private val LOG = logger<VtslsLanguageClient>()

    /** vtsls of the project got its settings before Vue LS was installed. It loads the plugins only at its start. */
    private val STARTED_WITHOUT_VUE = Key.create<Boolean>("restudio.vtsls.without.vue")

    /**
     * Starts vtsls again when it runs without `@vue/typescript-plugin`. Call it when Vue LS is installed. Without this,
     * a `.vue` file has no TypeScript errors and no declarations until the next start of the IDE.
     */
    fun restartForVue(project: Project): Boolean {
      if (project.getUserData(STARTED_WITHOUT_VUE) != true || VueBridge.vtslsSettings() == null) return false
      project.putUserData(STARTED_WITHOUT_VUE, null)
      ManagedServers.restart(project, VTSLS_SERVER_ID)
      return true
    }

    /**
     * The completion settings of vtsls.
     *
     * `suggest.autoImports` adds the exports of the modules that the file does not import to the completion list.
     * vtsls sends it to tsserver as `includeCompletionsForModuleExports`. The resolved item adds the import (LSP probe,
     * case vtsls-unimported). vtsls 0.3.0 has `true` as the default, but not with `false`. The client sets `true` so
     * that a change of the default does not remove these items.
     */
    fun completionSettings(): JsonObject {
      val language = { JsonObject().apply { add("suggest", JsonObject().apply { addProperty("autoImports", true) }) } }
      return JsonObject().apply {
        add("typescript", language())
        add("javascript", language())
      }
    }

    /**
     * The settings that the client sends to vtsls: [completionSettings], [projectDiagnostics] and [vue], when the
     * project has Vue LS.
     *
     * With [projectDiagnostics], vtsls pushes the errors of the closed files of the TypeScript project
     * (`typescript.tsserver.experimental.enableProjectDiagnostics`, LSP probe, case vtsls-closed-project). Without it,
     * vtsls pushes only for the open files (case vtsls-closed).
     */
    fun settings(vue: JsonObject?, projectDiagnostics: Boolean = false): JsonObject {
      val settings = completionSettings()
      settings.getAsJsonObject("typescript").add("tsserver", JsonObject().apply {
        add("experimental", JsonObject().apply { addProperty("enableProjectDiagnostics", projectDiagnostics) })
      })
      vue?.entrySet()?.forEach { (key, value) -> settings.add(key, value) }
      return settings
    }

    /** Tells each running vtsls that the settings changed. The function does not start a server. */
    fun settingsChanged() {
      for (project in ProjectManager.getInstance().openProjects) {
        val manager = LanguageServerManager.getInstance(project)
        if (manager.getServerStatus(VTSLS_SERVER_ID) != ServerStatus.started) continue
        val settings = settings(VueBridge.vtslsSettings(), WebSettings.getInstanceOrNull()?.projectDiagnostics ?: false)
        manager.getLanguageServer(VTSLS_SERVER_ID).thenAccept { item ->
          item?.workspaceService?.didChangeConfiguration(DidChangeConfigurationParams(settings))
        }
      }
    }

    /** The `id` of the vtsls `server` entry in `plugin.xml`. */
    const val VTSLS_SERVER_ID: String = "restudio.vtsls"
  }
}
