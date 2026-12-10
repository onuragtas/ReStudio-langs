package dev.restudio.core.lsp

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.redhat.devtools.lsp4ij.client.features.LSPClientFeatures
import com.redhat.devtools.lsp4ij.server.DefaultLauncherBuilder
import dev.restudio.core.CoreBundle
import dev.restudio.core.lsp.diagnostics.DiagnosticsBridge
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

  companion object {
    private val LOG = logger<TracingClientFeatures>()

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
  private val renameReasons = PrepareRenameReasons({ serverName(features) })

  init {
    super.wrapMessages(filter)
  }

  override fun wrapMessages(wrapper: Function<MessageConsumer, MessageConsumer>): Launcher.Builder<S> =
    super.wrapMessages { consumer -> wrapper.apply(filter.apply(consumer)) }

  /**
   * lsp4j calls this method one time for each direction. The incoming consumer is the [RemoteEndpoint]. The outgoing
   * consumer writes to the server. [PrepareRenameReasons] goes next to these consumers, after all the other wrappers.
   */
  override fun wrapMessageConsumer(consumer: MessageConsumer): MessageConsumer {
    if (consumer is RemoteEndpoint) return super.wrapMessageConsumer(renameReasons.toClient(consumer))
    val chain = super.wrapMessageConsumer(renameReasons.toServer(consumer))
    renameReasons.setOutput(chain)
    return chain
  }

  private companion object {
    fun serverName(features: TracingClientFeatures): String =
      runCatching { features.serverDefinition.displayName }.getOrNull() ?: CoreBundle.message("lsp.rename.server")
  }
}
