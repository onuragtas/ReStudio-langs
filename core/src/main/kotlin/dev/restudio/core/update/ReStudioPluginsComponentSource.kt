package dev.restudio.core.update

import com.intellij.ide.externalComponents.ExternalComponentSource
import com.intellij.ide.externalComponents.UpdatableExternalComponent
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.updateSettings.impl.UpdateSettings
import com.intellij.openapi.util.Pair
import com.intellij.util.text.VersionComparatorUtil
import dev.restudio.core.CoreBundle

/**
 * Puts the ReStudio plugins into the update check of the IDE, so that Help | Check for Updates also finds them. The
 * IDE shows a found update with an "Update" action; the action downloads the plugins and offers a restart.
 */
class ReStudioPluginsComponentSource : ExternalComponentSource {
  @Volatile
  private var found: kotlin.Pair<PluginRelease, List<PluginUpdate>>? = null

  override fun getAvailableVersions(indicator: ProgressIndicator?, updateSettings: UpdateSettings?): Collection<UpdatableExternalComponent> {
    val pending = PluginUpdateService.getInstance().pending() ?: return emptyList()
    found = pending
    return listOf(Component(pending.first.version))
  }

  override fun getCurrentVersions(): Collection<UpdatableExternalComponent> =
    listOfNotNull(PluginUpdateService.getInstance().currentVersion()?.let(::Component))

  override fun installUpdates(request: Collection<UpdatableExternalComponent>) {
    val (release, updates) = found ?: return
    PluginUpdateService.getInstance().installLater(release, updates)
  }

  override fun getName(): String = CoreBundle.message("plugin.update.title")

  override fun getStatuses(): Collection<Pair<String, String>> = emptyList()

  override fun getAllChannels(): List<String>? = null

  override fun isEnabled(): Boolean = PluginUpdateService.enabled() && PluginUpdateService.supported()

  /** All ReStudio plugins as one component, because they update together. */
  private class Component(val version: String) : UpdatableExternalComponent {
    override fun getKey(): Any = KEY

    override fun isUpdateFor(c: UpdatableExternalComponent?): Boolean =
      c !is Component || VersionComparatorUtil.compare(version, c.version) > 0

    override fun getName(): String = CoreBundle.message("plugin.update.component", version)

    override fun toString(): String = getName()
  }

  private companion object {
    const val KEY = "restudio-plugins"
  }
}
