package dev.restudio.data.ai.agent

import com.intellij.execution.testframework.sm.runner.SMTRunnerEventsAdapter
import com.intellij.execution.testframework.sm.runner.SMTestProxy
import com.intellij.openapi.project.Project

/**
 * Gives the test results of the Test Runner plugin to the run of the agent. The plugin loads this listener only when
 * the IDE has the Test Runner plugin.
 */
class AgentTestListener(private val project: Project) : SMTRunnerEventsAdapter() {
  private val collector get() = AgentTestEvents.getInstance(project).current

  override fun onTestingStarted(testsRoot: SMTestProxy.SMRootTestProxy) {
    collector?.started = true
  }

  override fun onTestingFinished(testsRoot: SMTestProxy.SMRootTestProxy) {
    collector?.finished = true
  }

  override fun onTestFinished(test: SMTestProxy) {
    val target = collector ?: return
    val status = when {
      test.isIgnored -> AgentTestResult.Status.IGNORED
      test.isDefect -> AgentTestResult.Status.FAILED
      else -> AgentTestResult.Status.PASSED
    }
    val message = if (status == AgentTestResult.Status.FAILED) listOfNotNull(test.errorMessage, test.stacktrace).joinToString("\n") else ""
    target.tests.add(AgentTestResult(name(test), status, message))
  }

  private fun name(test: SMTestProxy): String {
    val parent = test.parent?.takeUnless { it is SMTestProxy.SMRootTestProxy }?.name
    return if (parent.isNullOrEmpty()) test.name else "$parent.${test.name}"
  }
}
