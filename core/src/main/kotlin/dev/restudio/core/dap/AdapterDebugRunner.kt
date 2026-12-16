package dev.restudio.core.dap

import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.AsyncProgramRunner
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.ui.MessageType
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.frame.XSuspendContext
import com.redhat.devtools.lsp4ij.dap.DAPDebugProcess
import com.redhat.devtools.lsp4ij.dap.configurations.DAPCommandLineState
import com.redhat.devtools.lsp4ij.dap.configurations.DAPRunConfiguration
import com.intellij.execution.ExecutionResult
import dev.restudio.core.CoreBundle
import org.jetbrains.concurrency.Promise
import org.jetbrains.concurrency.rejectedPromise
import org.jetbrains.concurrency.resolvedPromise

/**
 * Starts the debug sessions of the language plugins.
 *
 * LSP4IJ has a runner for them too. But its session has no "Pause", its "Run to Cursor" removes the breakpoint before the
 * program gets there, and its console takes no input.
 */
class AdapterDebugRunner : AsyncProgramRunner<RunnerSettings>() {
  override fun getRunnerId(): String = "ReStudioDebugRunner"

  override fun canRun(executorId: String, profile: RunProfile): Boolean =
    executorId == DefaultDebugExecutor.EXECUTOR_ID && profile is DAPRunConfiguration && profile.serverId.orEmpty().startsWith(SERVER_ID_PREFIX)

  override fun execute(environment: ExecutionEnvironment, state: RunProfileState): Promise<RunContentDescriptor?> {
    FileDocumentManager.getInstance().saveAllDocuments()
    val dapState = state as DAPCommandLineState
    (dapState.serverDescriptor as? FileDebugAdapterDescriptor)?.let {
      dapState.consoleBuilder = AdapterConsoleBuilder(environment.project, it.input, hidesOutput = it.speaksOnStreams)
    }
    return try {
      val starter = object : XDebugProcessStarter() {
        override fun start(session: XDebugSession): XDebugProcess =
          AdapterDebugProcess(dapState, session, dapState.execute(environment.executor, this@AdapterDebugRunner))
      }
      resolvedPromise(XDebuggerManager.getInstance(environment.project).newSessionBuilder(starter).environment(environment).startSession().runContentDescriptor)
    }
    catch (e: Exception) {
      rejectedPromise(e)
    }
  }

  private companion object {
    /** Each language plugin gives this prefix to the `id` of its `debugAdapterServer`. */
    const val SERVER_ID_PREFIX = "restudio."
  }
}

internal class AdapterDebugProcess(state: DAPCommandLineState, session: XDebugSession, result: ExecutionResult) : DAPDebugProcess(state, session, result, true) {
  init {
    session.setPauseActionSupported((serverDescriptor as? FileDebugAdapterDescriptor)?.pauses != false)
  }

  /** Stops the newest process. The processes before it only wait for it, for example `npm` for the script. */
  override fun startPausing() {
    pause((serverDescriptor as? FileDebugAdapterDescriptor)?.clients.orEmpty().reversed())
  }

  private fun pause(clients: List<ExpressionClient>) {
    val client = clients.firstOrNull() ?: return
    client.pause().whenComplete { paused, failure ->
      if (failure != null) session.reportMessage(CoreBundle.message("debugger.pause.failed", (failure.cause ?: failure).message.orEmpty()), MessageType.WARNING)
      else if (!paused) pause(clients.drop(1))
    }
  }

  /** [FileBreakpointHandler] keeps the breakpoint until the program stops, here or at an other place. */
  override fun runToPosition(position: XSourcePosition, context: XSuspendContext?) {
    breakpointHandler.registerTemporaryBreakpoint(position).whenCompleteAsync({ _, _ -> resume(context) }, AppExecutorUtil.getAppExecutorService())
  }
}
