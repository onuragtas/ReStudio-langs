package dev.restudio.dotnet.sdk

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.coroutineToIndicator
import com.intellij.openapi.progress.runBlockingMaybeCancellable
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import dev.restudio.dotnet.DotnetBundle
import kotlin.coroutines.cancellation.CancellationException

/** The runtime install of a before-run step: it waits for the install and shows its progress in the status bar. */
object DotnetRuntimeStep {
  private val LOG = logger<DotnetRuntimeStep>()

  /**
   * Installs the runtime of [need] when the dotnet cannot run the app, and waits for the install.
   * Returns the result of [fail] with the reason when the install fails or the user cancels it.
   * Call it from a before-run step. Such a step runs in a background thread.
   */
  fun ensure(project: Project, need: DotnetRuntimes.Need, fail: (String) -> Boolean): Boolean {
    if (!DotnetRuntimes.canInstall(need)) return true
    val title = DotnetBundle.message("runtime.install.progress", need.channel)
    try {
      runBlockingMaybeCancellable {
        withBackgroundProgress(project, title) {
          coroutineToIndicator {
            DotnetRuntimes.ensure(need, ProgressManager.getInstance().progressIndicator ?: EmptyProgressIndicator())
          }
        }
      }
    }
    catch (e: Throwable) {
      if (e is ProcessCanceledException || e is CancellationException) return fail(DotnetBundle.message("runtime.install.cancelled", need.channel))
      LOG.warn("The .NET ${need.channel} runtime did not install", e)
      return fail(DotnetBundle.message("runtime.install.failed", need.channel, e.message ?: e.javaClass.simpleName))
    }
    return true
  }
}
