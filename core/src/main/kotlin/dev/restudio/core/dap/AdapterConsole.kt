package dev.restudio.core.dap

import com.intellij.execution.filters.TextConsoleBuilderImpl
import com.intellij.execution.impl.ConsoleState
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.impl.ConsoleViewRunningState
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputType
import com.intellij.execution.ui.ConsoleView
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.psi.search.GlobalSearchScope
import java.io.OutputStream

/**
 * Makes the console of a debug session. The console of LSP4IJ takes no text from the user, so a program that reads its
 * input waits forever.
 *
 * [input] is null when the program reads the input of the adapter. With [hidesOutput], the output of the adapter process
 * has the messages for the IDE. The text of the program comes as a message.
 */
internal class AdapterConsoleBuilder(project: Project, private val input: ProgramInput?, private val hidesOutput: Boolean) : TextConsoleBuilderImpl(project) {
  override fun createConsole(): ConsoleView = AdapterConsoleView(project, scope, input, hidesOutput)
}

private class AdapterConsoleView(project: Project, scope: GlobalSearchScope, input: ProgramInput?, hidesOutput: Boolean) :
  ConsoleViewImpl(project, scope, false, NotStarted(input, hidesOutput), true) {

  private class NotStarted(private val input: ProgramInput?, private val hidesOutput: Boolean) : ConsoleState.NotStartedStated() {
    override fun attachTo(console: ConsoleViewImpl, processHandler: ProcessHandler): ConsoleState {
      val program = Program(processHandler, input)
      val state = ConsoleViewRunningState(console, program, this, true, true)
      processHandler.addProcessListener(object : ProcessListener {
        override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
          if (!hidesOutput || !ProcessOutputType.isStdout(outputType)) program.notifyTextAvailable(event.text, outputType)
        }

        override fun processTerminated(event: ProcessEvent) = program.destroyProcess()
      })
      program.startNotify()
      if (processHandler.isProcessTerminated) program.destroyProcess()
      return state
    }
  }

  /** The process that the console shows: the text of the adapter process and the input of the program. */
  private class Program(private val adapter: ProcessHandler, private val input: ProgramInput?) : ProcessHandler() {
    override fun destroyProcessImpl() = notifyProcessTerminated(adapter.exitCode ?: 0)

    override fun detachProcessImpl() = notifyProcessDetached()

    override fun detachIsDefault(): Boolean = false

    override fun getProcessInput(): OutputStream? = input?.stream ?: adapter.processInput
  }
}
