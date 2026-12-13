package dev.restudio.data.ai.mcp

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import dev.restudio.data.ai.AiSecrets
import dev.restudio.data.ai.AiSettings
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataPasswords
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/** Starts and stops the MCP server of the IDE, as [AiSettings.mcpEnabled] says. */
@Service(Service.Level.APP)
class McpService : Disposable {
  @Volatile
  private var server: McpServer? = null

  /** The URL of the running server, or null. */
  val url: String? get() = server?.url

  /**
   * Starts or stops the server to match the settings. [restart] starts a running server again, for example with a new
   * token. The call reads the password safe, so do not call it on the EDT. It gives the error of a failed start.
   */
  @Synchronized
  fun sync(restart: Boolean = false): Exception? {
    if (restart || !AiSettings.mcpEnabled) stop()
    if (!AiSettings.mcpEnabled || server != null) return null
    return try {
      server = start(AiSecrets.mcpToken)
      null
    }
    catch (e: IOException) {
      LOG.warn("Cannot start the MCP server", e)
      e
    }
  }

  private fun start(token: String): McpServer {
    val saved = AiSettings.mcpPort
    val started = try {
      McpServer(newTools(), token, saved)
    }
    catch (e: IOException) {
      // Another program has the saved port. The server takes a new random port.
      if (saved == 0) throw e
      LOG.info("The MCP port $saved is not free", e)
      McpServer(newTools(), token, 0)
    }
    AiSettings.mcpPort = started.port
    return started
  }

  @Synchronized
  private fun stop() {
    server?.close()
    server = null
  }

  override fun dispose() = stop()

  companion object {
    private val LOG = logger<McpService>()

    fun getInstance(): McpService = service()

    /** The tools for the saved connections of the IDE. */
    fun newTools(): McpTools = McpTools(
      connections = { DataConnections.getInstance().all },
      allowWrites = { AiSettings.mcpAllowWrites },
      password = { DataPasswords.get(it.id) },
      sshSecret = { DataPasswords.getSsh(it.id) },
    )
  }
}

/** Starts the MCP server when the IDE opens a project and the setting is on. */
class McpStartup : ProjectActivity {
  override suspend fun execute(project: Project) {
    if (!AiSettings.mcpEnabled) return
    withContext(Dispatchers.IO) { McpService.getInstance().sync() }
  }
}
