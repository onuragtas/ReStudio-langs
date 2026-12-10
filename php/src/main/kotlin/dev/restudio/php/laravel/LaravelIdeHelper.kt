package dev.restudio.php.laravel

import com.google.gson.JsonParser
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.readAction
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import dev.restudio.core.lsp.ManagedServers
import dev.restudio.core.sdk.SdkTools
import dev.restudio.core.sdk.install.ToolInstaller
import dev.restudio.php.PhpBundle
import dev.restudio.php.docker.PhpDocker
import dev.restudio.php.docker.PhpDockerTarget
import dev.restudio.php.lsp.PhpServerFactory
import dev.restudio.php.run.ArtisanRunConfigurationProducer
import dev.restudio.php.sdk.PhpSdk
import org.jetbrains.annotations.Nls
import java.nio.charset.StandardCharsets
import java.nio.file.Path

/**
 * The stubs of `barryvdh/laravel-ide-helper` for a Laravel project.
 *
 * Laravel makes the facade aliases, for example `\Route`, and many magic methods at run time. The language server
 * does not see them, so it shows false errors such as `Class "Route" not found`. The package writes `_ide_helper.php`
 * and `.phpstorm.meta.php`, which declare these classes and methods. Phpactor indexes the files in the project root
 * when it starts.
 */
object LaravelIdeHelper {
  const val PACKAGE: String = "barryvdh/laravel-ide-helper"
  const val HELPER_FILE: String = "_ide_helper.php"

  /** The marker of a command that runs with the PHP of the project. */
  const val PHP: String = "php"

  /** The marker of a command that runs with Composer. */
  const val COMPOSER: String = "composer"

  /** `true` when the `composer.json` text [composerJson] requires `laravel/framework`. */
  fun requiresLaravel(composerJson: String): Boolean = requires(composerJson, "laravel/framework")

  /** `true` when the `composer.json` text [composerJson] requires [PACKAGE], also in `require-dev`. */
  fun requiresIdeHelper(composerJson: String): Boolean = requires(composerJson, PACKAGE)

  /** `true` when [root] is a Laravel project: it has `artisan` and its `composer.json` requires `laravel/framework`. */
  fun isLaravelRoot(root: VirtualFile): Boolean {
    if (!ArtisanRunConfigurationProducer.isLaravelRoot(root)) return false
    val composer = root.findChild("composer.json") ?: return false
    return requiresLaravel(VfsUtilCore.loadText(composer))
  }

  /** `true` when [root] has no [HELPER_FILE]. */
  fun isMissing(root: VirtualFile): Boolean = root.findChild(HELPER_FILE) == null

  /** `true` when the package is in `vendor/`, so that its artisan commands exist. */
  fun isInstalled(root: VirtualFile): Boolean = root.findFileByRelativePath("vendor/$PACKAGE")?.isDirectory == true

  /**
   * The commands that make the helper files. The first word is [PHP] or [COMPOSER]; [hostCommand] and [dockerCommand]
   * change it. When the package is not installed, Composer adds it as a development package first.
   * `ide-helper:models` is not in the list, because it needs a database connection.
   *
   * The artisan commands run without a memory limit. With the default limit of 128 MB, `ide-helper:meta` stops with
   * "Allowed memory size exhausted" on laravel.io (Laravel 13, ide-helper 3.8): it writes an 11 MB file.
   */
  fun commands(installed: Boolean): List<List<String>> = listOfNotNull(
    if (installed) null else listOf(COMPOSER, "require", "--dev", "--no-interaction", PACKAGE),
    listOf(PHP, *NO_MEMORY_LIMIT, "artisan", "ide-helper:generate"),
    listOf(PHP, *NO_MEMORY_LIMIT, "artisan", "ide-helper:meta"),
  )

  private val NO_MEMORY_LIMIT = arrayOf("-d", "memory_limit=-1")

  /** [command] on this computer. Returns `null` when [php] or [composer] is missing for it. */
  fun hostCommand(command: List<String>, php: String?, composer: List<String>?): List<String>? {
    val executable = when (command.first()) {
      PHP -> php?.let(::listOf)
      COMPOSER -> composer
      else -> listOf(command.first())
    } ?: return null
    return executable + command.drop(1)
  }

  /** [command] in the Docker container of [target], in [containerRoot]. The container has its own `php` and `composer`. */
  fun dockerCommand(docker: String, target: PhpDockerTarget, containerRoot: String, command: List<String>): List<String> =
    listOf(docker, "exec", "-w", containerRoot, target.container) + command

  private fun requires(composerJson: String, name: String): Boolean {
    val json = runCatching { JsonParser.parseString(composerJson) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject ?: return false
    return listOf("require", "require-dev").any { section -> json[section]?.takeIf { it.isJsonObject }?.asJsonObject?.has(name) == true }
  }
}

/**
 * Offers to make the ide-helper files when a Laravel project opens without them.
 *
 * The notification shows one time for each IDE session until the user makes the files or selects "Do not ask again".
 */
class LaravelIdeHelperActivity : ProjectActivity {
  override suspend fun execute(project: Project) {
    if (PropertiesComponent.getInstance(project).getBoolean(DISMISSED_KEY)) return
    val roots = readAction {
      ProjectRootManager.getInstance(project).contentRoots.filter { LaravelIdeHelper.isLaravelRoot(it) && LaravelIdeHelper.isMissing(it) }
    }
    for (root in roots) offer(project, root)
  }

  private fun offer(project: Project, root: VirtualFile) {
    val installed = LaravelIdeHelper.isInstalled(root)
    val content = if (installed) PhpBundle.message("laravel.ide.helper.offer", root.name)
    else PhpBundle.message("laravel.ide.helper.offer.install", root.name, LaravelIdeHelper.PACKAGE)
    NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
      .createNotification(content, NotificationType.INFORMATION)
      .addAction(NotificationAction.createSimpleExpiring(PhpBundle.message("laravel.ide.helper.generate")) { generate(project, root) })
      .addAction(NotificationAction.createSimpleExpiring(PhpBundle.message("laravel.ide.helper.dismiss")) {
        PropertiesComponent.getInstance(project).setValue(DISMISSED_KEY, true)
      })
      .notify(project)
  }

  companion object {
    private const val DISMISSED_KEY = "restudio.php.laravel.ide.helper.dismissed"
    private const val NOTIFICATION_GROUP = "ReStudio PHP"
    private const val TIMEOUT_MS = 600_000

    /**
     * Runs [LaravelIdeHelper.commands] in a background task, with the PHP of the project or in its Docker container.
     * After a success, the language server starts again, so that Phpactor indexes the new files.
     */
    fun generate(project: Project, root: VirtualFile) {
      object : Task.Backgroundable(project, PhpBundle.message("laravel.ide.helper.progress"), true) {
        override fun run(indicator: ProgressIndicator) {
          val target = PhpDocker.target(project)
          val containerRoot = target?.toContainer(root.path)
          if (target != null && containerRoot == null) {
            notify(project, PhpBundle.message("laravel.ide.helper.docker.outside", root.path, target.hostRoot), NotificationType.ERROR)
            return
          }
          for (command in LaravelIdeHelper.commands(LaravelIdeHelper.isInstalled(root))) {
            indicator.checkCanceled()
            val line = if (target != null && containerRoot != null) LaravelIdeHelper.dockerCommand(PhpDocker.docker(), target, containerRoot, command)
            else LaravelIdeHelper.hostCommand(
              command,
              if (command.first() == LaravelIdeHelper.PHP) ToolInstaller.findOrInstallNow(SdkTools.PHP, indicator)?.toString() else null,
              if (command.first() == LaravelIdeHelper.COMPOSER) PhpSdk.composerCommand(indicator) else null,
            )
            if (line == null) {
              val missing = if (command.first() == LaravelIdeHelper.COMPOSER) "composer.not.found" else "php.not.found"
              notify(project, PhpBundle.message(missing), NotificationType.ERROR)
              return
            }
            indicator.text2 = line.joinToString(" ")
            val commandLine = GeneralCommandLine(line)
              .withWorkingDirectory(Path.of(root.path))
              .withEnvironment(PhpSdk.environment())
              .withCharset(StandardCharsets.UTF_8)
            val output = CapturingProcessHandler(commandLine).runProcessWithProgressIndicator(indicator, TIMEOUT_MS)
            if (output.isCancelled) return
            if (output.exitCode != 0 || output.isTimeout) {
              val reason = output.stderr.ifBlank { output.stdout }.trim().takeLast(800)
              notify(project, PhpBundle.message("laravel.ide.helper.failed", line.joinToString(" "), reason), NotificationType.ERROR)
              return
            }
          }
          VfsUtil.markDirtyAndRefresh(false, true, true, root)
          ManagedServers.restart(project, PhpServerFactory.SERVER_ID)
          notify(project, PhpBundle.message("laravel.ide.helper.done", LaravelIdeHelper.HELPER_FILE), NotificationType.INFORMATION)
        }
      }.queue()
    }

    private fun notify(project: Project, @Nls content: String, type: NotificationType) {
      NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP).createNotification(content, type).notify(project)
    }
  }
}

/** Tools > Generate Laravel IDE Helper Files: makes the files again, for example after a new package. */
class GenerateIdeHelperAction : AnAction() {
  override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

  override fun update(e: AnActionEvent) {
    val project = e.project
    e.presentation.isEnabledAndVisible = project != null &&
      ProjectRootManager.getInstance(project).contentRoots.any(ArtisanRunConfigurationProducer::isLaravelRoot)
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    val root = ProjectRootManager.getInstance(project).contentRoots.firstOrNull(LaravelIdeHelper::isLaravelRoot)
    if (root == null) {
      NotificationGroupManager.getInstance().getNotificationGroup("ReStudio PHP")
        .createNotification(PhpBundle.message("laravel.ide.helper.no.project"), NotificationType.WARNING)
        .notify(project)
      return
    }
    LaravelIdeHelperActivity.generate(project, root)
  }
}
