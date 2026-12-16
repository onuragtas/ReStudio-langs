package dev.restudio.core.dap

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.RunConfigurationOptions
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandlerFactory
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputType
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.xdebugger.XDebugSession
import com.redhat.devtools.lsp4ij.dap.DAPDebugProcess
import com.redhat.devtools.lsp4ij.dap.DebugMode
import com.redhat.devtools.lsp4ij.dap.DebugServerWaitStrategy
import com.redhat.devtools.lsp4ij.dap.breakpoints.DAPBreakpointHandlerBase
import com.redhat.devtools.lsp4ij.dap.client.DAPClient
import com.redhat.devtools.lsp4ij.dap.configurations.DAPRunConfigurationOptions
import com.redhat.devtools.lsp4ij.dap.definitions.DebugAdapterServerDefinition
import com.redhat.devtools.lsp4ij.dap.descriptors.DefaultDebugAdapterDescriptor
import com.redhat.devtools.lsp4ij.settings.ServerTrace
import dev.restudio.core.CoreBundle
import java.util.concurrent.CopyOnWriteArrayList

/** The debug adapter of one debug session. It holds what the parts of the session share. */
open class FileDebugAdapterDescriptor(
  options: RunConfigurationOptions,
  environment: ExecutionEnvironment,
  definition: DebugAdapterServerDefinition,
  private val extensions: Set<String>,
  private val traits: Traits,
) : DefaultDebugAdapterDescriptor(options, environment, definition) {
  /** How the adapter differs from the others. */
  class Traits(
    /** Makes the help for the expressions that the adapter cannot evaluate. Most adapters need none. */
    val evaluation: () -> ExpressionEvaluation? = { null },
    /** See [ExpressionClient.escapesText]. */
    val escapesText: Boolean = true,
    /** See [FreshVariables]. */
    val copiesVariables: Boolean = false,
    /** The adapter can stop a running program. Xdebug cannot. */
    val pauses: Boolean = true,
    /** Changes the launch, so that the program reads its input from a file. It is null when the adapter gives its own input to the program. */
    val readInput: ((launch: Map<String, Any?>, input: ProgramInput) -> Map<String, Any?>)? = null,
  )

  /** The connections to the adapter. js-debug has one for each process of the program. */
  internal val clients = CopyOnWriteArrayList<ExpressionClient>()

  internal val stops = StopQueue<ExpressionClient>()

  /** The place for the text that the user types in the console. It is null when the program reads the input of the adapter. */
  internal val input: ProgramInput? = traits.readInput?.let { ProgramInput() }

  @Volatile
  internal var exitCode: Int? = null

  internal val pauses: Boolean get() = traits.pauses

  /** The adapter sends its messages on the standard output, not on a port. */
  internal val speaksOnStreams: Boolean get() = (options as? DAPRunConfigurationOptions)?.debugServerWaitStrategy != DebugServerWaitStrategy.TRACE

  /** The mode that the DAP client uses. LSP4IJ reads [getDebugMode] to decide about the start of the adapter. */
  protected open fun clientMode(mode: DebugMode): DebugMode = mode

  override fun isDebuggableFile(file: VirtualFile, project: Project): Boolean = file.extension in extensions

  override fun createBreakpointHandler(session: XDebugSession, project: Project): DAPBreakpointHandlerBase<*> =
    FileBreakpointHandler(session, this, project)

  override fun createClient(
    debugProcess: DAPDebugProcess,
    dapParameters: Map<String, Any?>,
    isDebug: Boolean,
    debugMode: DebugMode,
    serverTrace: ServerTrace,
    parentClient: DAPClient?,
  ): DAPClient {
    val mode = clientMode(debugMode)
    val change = traits.readInput?.takeIf { parentClient == null && mode == DebugMode.LAUNCH && input?.open() == true }
    val parameters = change?.invoke(dapParameters, input!!) ?: dapParameters
    @Suppress("UNCHECKED_CAST")
    return ExpressionClient(debugProcess, parameters as Map<String, Any>, isDebug, mode, serverTrace, parentClient, traits.evaluation(), traits.escapesText, traits.copiesVariables)
      .also(clients::add)
  }

  /** LSP4IJ writes the exit code of the adapter in the console. Here the console shows the one of the program ([ExpressionClient.exited]). */
  override fun startServer(commandLine: GeneralCommandLine): OSProcessHandler {
    val handler = ProcessHandlerFactory.getInstance().createColoredProcessHandler(commandLine)
    commandLine.getUserData(SERVER_PORT)?.let { handler.putUserData(SERVER_PORT, it) }
    handler.addProcessListener(object : ProcessListener {
      override fun processWillTerminate(event: ProcessEvent, willBeDestroyed: Boolean) {
        input?.close()
      }

      override fun processTerminated(event: ProcessEvent) {
        input?.close()
        // The program is still there, but nobody controls it. Without this text, the session ends without a reason.
        if (exitCode == null && event.exitCode != 0 && event.exitCode < SIGNAL) {
          handler.notifyTextAvailable(CoreBundle.message("debugger.adapter.ended", event.exitCode) + "\n", ProcessOutputType.SYSTEM)
        }
      }
    })
    return handler
  }

  private companion object {
    /** An exit code from here on tells that a signal ended the process. "Stop" does this. */
    const val SIGNAL = 128
  }
}
