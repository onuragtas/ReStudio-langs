package dev.restudio.data.ai.agent

import com.intellij.execution.ExecutionListener
import com.intellij.execution.ExecutionManager
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/** A run configuration of the IDE. [type] is the name of its kind, for example "JUnit" or "Shell Script". */
data class AgentRunConfiguration(val name: String, val type: String)

/** The result of one test. [status] is passed, failed or ignored. [message] has the error and the stack trace. */
data class AgentTestResult(val name: String, val status: Status, val message: String = "") {
  enum class Status { PASSED, FAILED, IGNORED }
}

/**
 * The result of a run configuration. [exitCode] is null when the run did not stop in time and the agent stopped it.
 * [tests] is empty when the run has no tests.
 */
data class AgentRunResult(val exitCode: Int?, val output: String, val tests: List<AgentTestResult> = emptyList())

/** The text of a run result for the model. */
object AgentRunFormat {
  /** The most failed tests that the text shows in full. */
  const val MAX_FAILED = 10

  private const val MAX_STACK_LINES = 12

  fun format(name: String, result: AgentRunResult, timeoutSeconds: Int): String = buildString {
    append(result.exitCode?.let { "The run configuration $name stopped. Exit code $it." }
           ?: "The run configuration $name did not stop in $timeoutSeconds seconds and was stopped.")
    val tests = result.tests
    if (tests.isNotEmpty()) {
      val failed = tests.filter { it.status == AgentTestResult.Status.FAILED }
      val ignored = tests.count { it.status == AgentTestResult.Status.IGNORED }
      append("\nTests: ${tests.size - failed.size - ignored} passed, ${failed.size} failed, $ignored ignored.")
      if (failed.isNotEmpty()) {
        append("\nFailed tests:")
        failed.take(MAX_FAILED).forEach { test ->
          append("\n- ${test.name}")
          val lines = test.message.trim().lines().filter { it.isNotBlank() }
          lines.take(MAX_STACK_LINES).forEach { append("\n  ").append(it.trim()) }
          if (lines.size > MAX_STACK_LINES) append("\n  [${lines.size - MAX_STACK_LINES} more lines]")
        }
        if (failed.size > MAX_FAILED) append("\n[${failed.size - MAX_FAILED} more failed tests.]")
      }
    }
    val output = AgentTools.shorten(result.output)
    append(if (output.isBlank()) "\nNo output." else "\nOutput:\n$output")
  }
}

/**
 * Collects the test results of a run. The optional listener of the Test Runner plugin ([AgentTestListener]) fills
 * the current collector. Without that plugin, the results stay empty.
 */
@Service(Service.Level.PROJECT)
class AgentTestEvents {
  class Collector {
    val tests = CopyOnWriteArrayList<AgentTestResult>()

    @Volatile var started = false

    @Volatile var finished = false
  }

  @Volatile var current: Collector? = null

  companion object {
    fun getInstance(project: Project): AgentTestEvents = project.service()
  }
}

/** Runs the run configurations of the IDE for the agent. */
object AgentRunConfigurations {
  private const val MAX_OUTPUT = 400_000
  private const val POLL_MILLIS = 200L
  private const val TEST_TREE_WAIT_MILLIS = 3_000L

  fun list(project: Project): List<AgentRunConfiguration> =
    RunManager.getInstance(project).allSettings.map { AgentRunConfiguration(it.name, it.type.displayName) }

  /**
   * Runs the configuration [name] with the Run executor, as the Run button does, and waits until it stops. It stops the
   * run after [timeoutSeconds] or when [cancelled] gives true.
   */
  fun run(project: Project, name: String, timeoutSeconds: Long, cancelled: () -> Boolean, progress: (String) -> Unit): AgentRunResult {
    val settings = RunManager.getInstance(project).allSettings.firstOrNull { it.name == name }
                   ?: throw AgentToolError("No run configuration $name. Use list_run_configurations.")
    val output = StringBuffer()
    val exitCode = AtomicReference<Int?>()
    val done = java.util.concurrent.CountDownLatch(1)
    val failure = AtomicReference<String?>()
    val handler = AtomicReference<ProcessHandler?>()
    val collector = AgentTestEvents.Collector()
    val events = AgentTestEvents.getInstance(project)
    val connection = project.messageBus.connect()
    try {
      var executionId = 0L
      val listener = object : ProcessListener {
        override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
          if (output.length < MAX_OUTPUT) output.append(event.text)
          progress(event.text)
        }

        override fun processTerminated(event: ProcessEvent) {
          exitCode.set(event.exitCode)
          done.countDown()
        }
      }
      fun attach(env: ExecutionEnvironment, process: ProcessHandler) {
        if (env.executionId != executionId || !handler.compareAndSet(null, process)) return
        process.addProcessListener(listener)
        if (process.isProcessTerminated) {
          exitCode.set(process.exitCode)
          done.countDown()
        }
      }
      connection.subscribe(ExecutionManager.EXECUTION_TOPIC, object : ExecutionListener {
        override fun processStarting(executorId: String, env: ExecutionEnvironment, handler: ProcessHandler) = attach(env, handler)
        override fun processStarted(executorId: String, env: ExecutionEnvironment, handler: ProcessHandler) = attach(env, handler)
        override fun processNotStarted(executorId: String, env: ExecutionEnvironment, cause: Throwable?) {
          if (env.executionId != executionId) return
          failure.set(cause?.message ?: "The IDE could not start it.")
          done.countDown()
        }
      })
      val env = environment(settings)
      executionId = env.executionId
      events.current = collector
      ApplicationManager.getApplication().invokeAndWait({
        FileDocumentManager.getInstance().saveAllDocuments()
        ProgramRunnerUtil.executeConfiguration(env, false, false)
      }, ModalityState.defaultModalityState())
      val deadline = System.currentTimeMillis() + timeoutSeconds * 1000
      while (!done.await(POLL_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
        if (cancelled() || System.currentTimeMillis() > deadline) {
          handler.get()?.destroyProcess()
          return AgentRunResult(null, output.toString(), collector.tests.toList())
        }
      }
      failure.get()?.let { throw AgentToolError("The run configuration $name did not start: $it") }
      // The test tree gets the last events a moment after the process stops.
      val treeDeadline = System.currentTimeMillis() + TEST_TREE_WAIT_MILLIS
      while (collector.started && !collector.finished && System.currentTimeMillis() < treeDeadline) Thread.sleep(POLL_MILLIS)
      return AgentRunResult(exitCode.get(), output.toString(), collector.tests.toList())
    }
    finally {
      if (events.current === collector) events.current = null
      connection.disconnect()
    }
  }

  private fun environment(settings: RunnerAndConfigurationSettings): ExecutionEnvironment {
    val env = ExecutionEnvironmentBuilder.createOrNull(DefaultRunExecutor.getRunExecutorInstance(), settings)?.build()
              ?: throw AgentToolError("The run configuration ${settings.name} cannot run with the Run executor.")
    env.assignNewExecutionId()
    return env
  }
}
