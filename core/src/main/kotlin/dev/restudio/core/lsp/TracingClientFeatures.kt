package dev.restudio.core.lsp

import com.intellij.openapi.application.PathManager
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.registry.Registry
import com.intellij.util.concurrency.AppExecutorUtil
import com.redhat.devtools.lsp4ij.client.features.LSPClientFeatures
import com.redhat.devtools.lsp4ij.server.DefaultLauncherBuilder
import dev.restudio.core.CoreBundle
import dev.restudio.core.lsp.diagnostics.DiagnosticsBridge
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.jsonrpc.Launcher
import org.eclipse.lsp4j.jsonrpc.MessageConsumer
import org.eclipse.lsp4j.jsonrpc.RemoteEndpoint
import org.eclipse.lsp4j.jsonrpc.messages.Message
import org.eclipse.lsp4j.services.LanguageServer
import java.io.PrintWriter
import java.nio.file.Files
import java.nio.file.Path
import java.util.function.Function

/**
 * Writes all the messages between the IDE and a language server to `<log directory>/restudio-lsp/<server id>.log`.
 *
 * It traces only when the `dev.restudio` log category is at the debug level (Help > Diagnostic Tools > Debug Log
 * Settings). Thus a user can send the real traffic of a problem without a debugger.
 *
 * A subclass can also change the messages in [filterMessage].
 *
 * The formatting requests get the indent of the code style of the file ([CodeStyleFormattingFeature]).
 *
 * [diagnosticsBridge] shows the diagnostics of the files that are not open in the Problems tool window.
 */
open class TracingClientFeatures : LSPClientFeatures() {
  init {
    formattingFeature = CodeStyleFormattingFeature()
  }

  /** Reads all the messages (after [filterMessage]) and collects the diagnostics of the closed files. */
  val diagnosticsBridge: DiagnosticsBridge = DiagnosticsBridge(this)

  override fun <S : LanguageServer> createLauncherBuilder(): Launcher.Builder<S> {
    diagnosticsBridge.reset()
    val builder = FilteringLauncherBuilder<S>(this)
    if (!LOG.isDebugEnabled) return builder
    val file = traceFile(serverDefinition.id)
    Files.createDirectories(file.parent)
    LOG.debug("Tracing ${serverDefinition.id} to $file")
    return builder.traceMessages(PrintWriter(Files.newBufferedWriter(file), true))
  }

  /**
   * Returns the message that goes on. The method sees the messages in both directions.
   *
   * It runs on the threads of the connection. It can change [message] in place.
   */
  open fun filterMessage(message: Message): Message = message

  /**
   * Makes the check of the edits of the server: the library check and the rename preview ([ServerEdits]). The
   * project and the server are known only after the server starts, so the parts get them when they run.
   */
  open fun createServerEdits(): ServerEdits {
    val serverName = { serverName(this) }
    return ServerEdits(
      isLibrary = { uri -> ProjectLibraryCheck(project, ::findFileByUri)(uri) },
      preview = { edit, params, warnings, done ->
        UsageViewRenamePreview(project, serverName, ::findFileByUri).show(edit, params, warnings, done)
      },
      notifyRejected = { library -> notifyRejected(serverName(), library) },
      previewEnabled = { Registry.`is`(RENAME_PREVIEW_KEY, true) },
      execute = { task -> AppExecutorUtil.getAppExecutorService().execute(task) },
      warnings = ::renameWarnings,
    )
  }

  /**
   * Finds the places that the server does not change for the rename [params], but that can use the old name. The
   * rename preview shows them. It runs on a background thread, before the IDE applies the rename.
   */
  open fun renameWarnings(params: RenameParams): RenameWarnings? = null

  private fun notifyRejected(server: String, library: Set<String>) {
    NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
      .createNotification(CoreBundle.message("lsp.edit.library.rejected", server, library.size, LibraryEdits.names(library)), NotificationType.WARNING)
      .notify(project)
  }

  companion object {
    private val LOG = logger<TracingClientFeatures>()

    /** The registry key that turns the rename preview on or off. */
    const val RENAME_PREVIEW_KEY: String = "restudio.lsp.rename.preview"

    private const val NOTIFICATION_GROUP = "ReStudio"

    /** The name of the server for the user. */
    fun serverName(features: TracingClientFeatures): String =
      runCatching { features.serverDefinition.displayName }.getOrNull() ?: CoreBundle.message("lsp.rename.server")

    /** The directory of the trace files. */
    fun traceDirectory(): Path = Path.of(PathManager.getLogPath(), "restudio-lsp")

    /** The trace file of the language server [serverId]. */
    fun traceFile(serverId: String): Path = traceDirectory().resolve("$serverId.log")
  }
}

/**
 * Applies [TracingClientFeatures.filterMessage] to all the messages.
 *
 * LSP4IJ sets its own message wrapper with [wrapMessages] after it gets the builder. A builder keeps only one wrapper,
 * so LSP4IJ would remove the filter. Thus this builder joins the two wrappers.
 */
class FilteringLauncherBuilder<S : LanguageServer>(features: TracingClientFeatures) : DefaultLauncherBuilder<S>(features) {
  private val filter = Function<MessageConsumer, MessageConsumer> { consumer ->
    MessageConsumer { message ->
      val filtered = features.filterMessage(message)
      features.diagnosticsBridge.onMessage(filtered)
      consumer.consume(filtered)
    }
  }

  /** Gives the reason when the server rejects a rename. It applies to all the servers of ReStudio. */
  private val renameReasons = PrepareRenameReasons({ TracingClientFeatures.serverName(features) })

  /** Blocks the library edits and shows the rename preview. It applies to all the servers of ReStudio. */
  private val serverEdits = features.createServerEdits()

  init {
    super.wrapMessages(filter)
  }

  override fun wrapMessages(wrapper: Function<MessageConsumer, MessageConsumer>): Launcher.Builder<S> =
    super.wrapMessages { consumer -> wrapper.apply(filter.apply(consumer)) }

  /**
   * lsp4j calls this method one time for each direction. The incoming consumer is the [RemoteEndpoint]. The outgoing
   * consumer writes to the server. [PrepareRenameReasons] goes next to these consumers, after all the other wrappers.
   * [ServerEdits] goes before it. Thus [ServerEdits] does not hold the responses to the rename requests of
   * [PrepareRenameReasons].
   */
  override fun wrapMessageConsumer(consumer: MessageConsumer): MessageConsumer {
    if (consumer is RemoteEndpoint) return super.wrapMessageConsumer(serverEdits.toClient(renameReasons.toClient(consumer)))
    val chain = super.wrapMessageConsumer(serverEdits.toServer(renameReasons.toServer(consumer)))
    renameReasons.setOutput(chain)
    return chain
  }
}
