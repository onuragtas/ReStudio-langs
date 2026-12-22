package dev.restudio.core.update

import com.intellij.ide.plugins.PluginInstaller
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.ide.plugins.loadDescriptorFromArtifact
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.application.ex.ApplicationManagerEx
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.updateSettings.impl.UpdateSettings
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.util.io.HttpRequests
import dev.restudio.core.CoreBundle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * Finds and installs the updates of the ReStudio plugins. It checks after the start and every hour, when the IDE
 * setting "Check for plugin updates" is on. The user starts the update from the notification, and a restart applies it.
 */
@Service(Service.Level.APP)
class PluginUpdateService(private val scope: CoroutineScope) {
  private val started = AtomicBoolean()
  private val mutex = Mutex()

  /** The version that waits for a restart. The service does not offer it again. */
  @Volatile
  private var installedVersion: String? = null

  /** The version that the periodic check showed. It shows a version once; a manual check shows it again. */
  @Volatile
  private var offeredVersion: String? = null

  /** Starts the periodic check once for the IDE. */
  fun start() {
    if (!enabled() || !started.compareAndSet(false, true)) return
    scope.launch {
      delay(30.seconds)
      while (true) {
        if (UpdateSettings.getInstance().isPluginsCheckNeeded) check(project = null, manual = false)
        delay(1.hours)
      }
    }
  }

  /** Checks now. A manual check also tells the user when there is no update. */
  fun checkNow(project: Project?) {
    scope.launch { check(project, manual = true) }
  }

  /**
   * The release that updates the loaded plugins, with those updates, or null. It blocks; the update check of the IDE
   * calls it in the background. A version that waits for a restart gives null.
   */
  fun pending(): Pair<PluginRelease, List<PluginUpdate>>? {
    if (!supported()) return null
    val release = PluginUpdates.parse(HttpRequests.request(PluginUpdates.manifestUrl()).productNameAsUserAgent().readString())
    if (release.version == installedVersion) return null
    return PluginUpdates.updates(release, loadedPlugins()).takeIf { it.isNotEmpty() }?.let { release to it }
  }

  /** Downloads and installs [updates] in the background, then offers the restart. */
  fun installLater(release: PluginRelease, updates: List<PluginUpdate>) {
    scope.launch { install(null, release, updates) }
  }

  /** The version of the loaded ReStudio plugins, or null in a development build. */
  fun currentVersion(): String? = loadedPlugins().firstOrNull { it.id == PluginUpdates.ID_PREFIX + "core" }?.version

  private suspend fun check(project: Project?, manual: Boolean) {
    if (!supported()) {
      if (manual) notify(project, CoreBundle.message("plugin.update.unsupported"), NotificationType.WARNING)
      return
    }
    val release = try {
      withContext(Dispatchers.IO) { PluginUpdates.parse(HttpRequests.request(PluginUpdates.manifestUrl()).productNameAsUserAgent().readString()) }
    }
    catch (e: Exception) {
      if (e is kotlinx.coroutines.CancellationException) throw e
      thisLogger().info("The check of the ReStudio plugin updates failed", e)
      if (manual) notify(project, CoreBundle.message("plugin.update.failed", e.message ?: e.javaClass.simpleName), NotificationType.WARNING)
      return
    }
    if (release.version == installedVersion) {
      if (manual) offerRestart(project, release.version)
      return
    }
    val updates = PluginUpdates.updates(release, loadedPlugins())
    if (updates.isEmpty()) {
      if (manual) notify(project, CoreBundle.message("plugin.update.none"), NotificationType.INFORMATION)
      return
    }
    if (!manual && offeredVersion == release.version) return
    offeredVersion = release.version
    val notification = group().createNotification(CoreBundle.message("plugin.update.available.title"),
                                                  CoreBundle.message("plugin.update.available", release.version, updates.size),
                                                  NotificationType.INFORMATION)
    notification.addAction(NotificationAction.createSimpleExpiring(CoreBundle.message("plugin.update.action.update")) {
      scope.launch { install(project, release, updates) }
    })
    notification.notify(project)
  }

  private suspend fun install(project: Project?, release: PluginRelease, updates: List<PluginUpdate>) = mutex.withLock {
    if (installedVersion == release.version) return@withLock
    try {
      val title = CoreBundle.message("plugin.update.progress", release.version)
      val ready = if (project != null) withBackgroundProgress(project, title) { download(release, updates) } else download(release, updates)
      val pluginsDir = PathManager.getPluginsDir()
      for ((update, file) in ready) {
        val descriptor = withContext(Dispatchers.IO) { loadDescriptorFromArtifact(file, null) }
                         ?: error(CoreBundle.message("plugin.update.invalid", update.file.name))
        PluginInstaller.installAfterRestart(descriptor, file, PluginUpdates.replaceable(update.plugin, pluginsDir), true)
      }
      installedVersion = release.version
      offerRestart(project, release.version)
    }
    catch (e: Exception) {
      if (e is kotlinx.coroutines.CancellationException) throw e
      thisLogger().warn("The update of the ReStudio plugins failed", e)
      notify(project, CoreBundle.message("plugin.update.failed", e.message ?: e.javaClass.simpleName), NotificationType.ERROR)
    }
  }

  /** Downloads and checks all zips first. One bad zip stops the whole update, so the plugins keep one version. */
  private suspend fun download(release: PluginRelease, updates: List<PluginUpdate>): List<Pair<PluginUpdate, Path>> =
    withContext(Dispatchers.IO) {
      val build = ApplicationInfo.getInstance().build
      val dir = Files.createDirectories(PathManager.getSystemDir().resolve("restudio-plugin-updates"))
      updates.map { update ->
        val file = Files.createTempFile(dir, "restudio-", "-" + update.file.name)
        HttpRequests.request(PluginUpdates.fileUrl(PluginUpdates.manifestUrl(), release.version, update.file)).productNameAsUserAgent().saveToFile(file, null)
        val actual = PluginUpdates.sha256(file)
        check(actual == update.file.sha256) { CoreBundle.message("plugin.update.checksum", update.file.name) }
        val descriptor = loadDescriptorFromArtifact(file, build) ?: error(CoreBundle.message("plugin.update.invalid", update.file.name))
        check(descriptor.pluginId.idString == update.plugin.id) { CoreBundle.message("plugin.update.invalid", update.file.name) }
        check(PluginManagerCore.isCompatible(descriptor, build)) { CoreBundle.message("plugin.update.incompatible", update.file.name, build) }
        update to file
      }
    }

  private fun offerRestart(project: Project?, version: String) {
    val notification = group().createNotification(CoreBundle.message("plugin.update.ready.title"),
                                                  CoreBundle.message("plugin.update.ready", version), NotificationType.INFORMATION)
    notification.addAction(NotificationAction.createSimpleExpiring(CoreBundle.message("plugin.update.action.restart")) {
      ApplicationManagerEx.getApplicationEx().restart(true)
    })
    notification.notify(project)
  }

  private fun notify(project: Project?, text: String, type: NotificationType) {
    group().createNotification(CoreBundle.message("plugin.update.title"), text, type).notify(project)
  }

  private fun group() = NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)

  private fun loadedPlugins(): List<LoadedPlugin> = PluginManagerCore.loadedPlugins
    .filter { it.pluginId.idString.startsWith(PluginUpdates.ID_PREFIX) }
    .map { LoadedPlugin(it.pluginId.idString, it.version.orEmpty(), it.pluginPath) }

  companion object {
    private const val NOTIFICATION_GROUP = "ReStudio Plugin Updates"

    fun getInstance(): PluginUpdateService = service()

    /** False in the tests, in a headless IDE and when the user turned the checks off with a property. */
    fun enabled(): Boolean {
      val app = ApplicationManager.getApplication()
      return !app.isUnitTestMode && !app.isHeadlessEnvironment && System.getProperty(PluginUpdates.CHECK_PROPERTY) != "false"
    }

    /** True when the IDE loads a newer installed copy of a plugin of its directory. Older ReStudio builds do not. */
    fun supported(): Boolean = java.lang.Boolean.getBoolean(PluginUpdates.IDE_PROPERTY)
  }
}

