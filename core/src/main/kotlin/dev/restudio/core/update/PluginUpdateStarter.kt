package dev.restudio.core.update

import com.intellij.ide.AppLifecycleListener

/** Starts the periodic check of the ReStudio plugin updates when the IDE starts, also without an open project. */
class PluginUpdateStarter : AppLifecycleListener {
  override fun appStarted() = PluginUpdateService.getInstance().start()
}
