package dev.restudio.core.sdk.install

import com.google.gson.JsonParser
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.NioFiles
import com.intellij.util.io.Decompressor
import com.intellij.util.io.HttpRequests
import dev.restudio.core.CoreBundle
import dev.restudio.core.sdk.Tool
import dev.restudio.core.sdk.ToolLocator
import dev.restudio.core.sdk.ToolRegistry
import dev.restudio.core.sdk.ToolSettings
import org.jetbrains.annotations.Nls
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

/**
 * Installs the pinned version of a [Tool] from its [InstallRecipe].
 *
 * The install runs in a background task with a progress indicator. A missing tool installs without a question.
 * When the install needs another tool, for example `dotnet` for a .NET tool, that tool installs first.
 * The installer updates only a tool of which ReStudio has an [own build][InstallRecipe.isOwnBuild] by itself. A new pinned version of an installed tool installs only when the user
 * clicks "Install", in a notification or on the settings page.
 */
object ToolInstaller {
  /** The marker file in a version directory while an install runs. [ToolLocator] skips such a directory. */
  private const val INSTALLING_MARKER = ".restudio-installing"
  private const val NOTIFICATION_GROUP = "ReStudio"

  /** A build outside the workspace of the user. */
  private val GO_ENVIRONMENT = mapOf("GOWORK" to "off", "GOFLAGS" to "")

  private val running = ConcurrentHashMap.newKeySet<String>()
  private val offered = ConcurrentHashMap.newKeySet<String>()
  private val locks = ConcurrentHashMap<String, Any>()

  /** Returns the version directory of [recipe]: `~/.restudio-dev/tools/<tool id>/<version>`. */
  fun versionDirectory(tool: Tool, recipe: InstallRecipe): Path = ToolLocator.TOOLS_DIRECTORY.resolve(tool.id).resolve(recipe.version)

  /** Returns the executable of the pinned version, or `null` when that version is not installed. */
  fun installedPath(tool: Tool, recipe: InstallRecipe): Path? {
    val directory = versionDirectory(tool, recipe)
    if (isInstalling(directory)) return null
    return directory.resolve(recipe.executable).takeIf { Files.isRegularFile(it) }
  }

  /** `true` when an install into [versionDirectory] did not finish. */
  fun isInstalling(versionDirectory: Path): Boolean = Files.exists(versionDirectory.resolve(INSTALLING_MARKER))

  /**
   * Returns the tool that installs [tool]: the tool itself when it has a recipe, else [Tool.providedBy].
   *
   * The result is `null` when this computer has no install for the tool.
   */
  fun installerOf(tool: Tool): Tool? = when {
    tool.recipe != null -> tool
    tool.providedBy?.recipe != null -> tool.providedBy
    else -> null
  }

  /**
   * Returns the path of [tool], as [ToolLocator.find] does.
   *
   * When the tool is missing and has an install, the install starts in the background without a question.
   * A missing tool without an install gives a notification one time for each tool in an IDE session.
   * [onInstalled] runs after a successful install. Until then, the function returns `null`.
   * The user override and a tool on the PATH stop the install.
   * When ReStudio has an own build of the tool, it installs in the background, and this returns the other version until then.
   * An older managed version gives a notification with an "Install" action. It shows one time for each tool in an IDE session.
   */
  fun findOrInstall(project: Project?, tool: Tool, onInstalled: (Path) -> Unit = {}): Path? {
    val found = ToolLocator.find(tool)
    if (found == null) {
      if (installerOf(tool) != null) install(project, tool, onInstalled)
      else if (offered.add(tool.id)) notify(project, CoreBundle.message("tool.missing", tool.displayName), NotificationType.WARNING)
      return null
    }
    val recipe = tool.recipe ?: return found
    if (ToolSettings.getInstanceOrNull()?.override(tool.id) != null) return found
    if (installedPath(tool, recipe) == found) return found
    if (recipe.isOwnBuild) {
      // The own build has corrections that no other version has. This session uses the version that is there.
      if (offered.add(tool.id)) install(project, tool)
      return found
    }
    if (!found.startsWith(ToolLocator.TOOLS_DIRECTORY.resolve(tool.id))) return found
    if (offered.add(tool.id)) {
      notify(
        project, CoreBundle.message("tool.update.available", tool.displayName, recipe.version), NotificationType.INFORMATION,
        CoreBundle.message("tool.install.action", recipe.version),
      ) { install(project, tool, onInstalled) }
    }
    return found
  }

  /**
   * Returns the path of [tool]. When the tool is missing and has an install, it installs the tool in the current thread first.
   * Call it only in a background thread, for example in a task that needs the tool now.
   *
   * The result is `null` when the tool is missing and has no install.
   */
  fun findOrInstallNow(tool: Tool, indicator: ProgressIndicator): Path? {
    ToolLocator.find(tool)?.let { return it }
    val installer = installerOf(tool) ?: return null
    val recipe = installer.recipe ?: return null
    val text = indicator.text
    indicator.text = CoreBundle.message("tool.install.progress", installer.displayName, recipe.version)
    installNow(installer, recipe, indicator)
    indicator.text = text
    return ToolLocator.find(tool)
  }

  /**
   * Installs the pinned version of [tool] in a background task. It does nothing when the same tool installs already.
   *
   * For a tool without a recipe, it installs [Tool.providedBy].
   * [onInstalled] gets the path of the executable. It runs on the EDT.
   */
  fun install(project: Project?, tool: Tool, onInstalled: (Path) -> Unit = {}) {
    val installer = installerOf(tool) ?: return
    val recipe = installer.recipe ?: return
    if (!running.add(installer.id)) return
    object : Task.Backgroundable(project, CoreBundle.message("tool.install.progress", installer.displayName, recipe.version), true) {
      private var result: Path? = null

      override fun run(indicator: ProgressIndicator) {
        installNow(installer, recipe, indicator)
        result = ToolLocator.find(tool) ?: throw ToolInstallException(CoreBundle.message("tool.install.no.executable", tool.executable))
      }

      override fun onSuccess() {
        val path = result ?: return
        notify(project, CoreBundle.message("tool.install.done", installer.displayName, recipe.version), NotificationType.INFORMATION)
        onInstalled(path)
      }

      override fun onThrowable(error: Throwable) {
        LOG.warn("Cannot install ${installer.id} ${recipe.version}", error)
        val reason = (error as? ToolInstallException)?.message ?: error.toString()
        notify(project, CoreBundle.message("tool.install.failed", installer.displayName, recipe.version, reason), NotificationType.ERROR)
      }

      override fun onFinished() {
        running.remove(installer.id)
      }
    }.queue()
  }

  /**
   * Installs [recipe] in the current thread and returns the executable. Call it only in a background thread.
   *
   * Two calls for the same tool do not run at the same time. The second call finds the result of the first call.
   */
  fun installNow(tool: Tool, recipe: InstallRecipe, indicator: ProgressIndicator): Path =
    synchronized(locks.computeIfAbsent(tool.id) { Any() }) { installLocked(tool, recipe, indicator) }

  private fun installLocked(tool: Tool, recipe: InstallRecipe, indicator: ProgressIndicator): Path {
    installedPath(tool, recipe)?.let { return it }
    val directory = versionDirectory(tool, recipe)
    if (Files.exists(directory)) NioFiles.deleteRecursively(directory)
    Files.createDirectories(directory)
    val marker = Files.createFile(directory.resolve(INSTALLING_MARKER))
    try {
      when (recipe) {
        is InstallRecipe.Npm -> run(
          indicator, directory, required(recipe, indicator), "install", "--prefix", directory.toString(), "--no-save", "--no-audit", "--no-fund",
          "${recipe.packageName}@${recipe.version}", *recipe.extraPackages.toTypedArray(),
        )
        is InstallRecipe.GoInstall -> {
          val go = required(recipe, indicator)
          if (recipe.patch == null) {
            run(indicator, directory, go, "install", "${recipe.module}@${recipe.version}", environment = mapOf("GOBIN" to directory.toString()))
          }
          else buildPatched(indicator, directory, go, recipe, recipe.patch)
        }
        is InstallRecipe.DotnetTool -> run(
          indicator, directory, required(recipe, indicator), "tool", "install", recipe.packageId, "--version", recipe.version,
          "--tool-path", directory.toString(), environment = mapOf("DOTNET_CLI_UI_LANGUAGE" to "en"),
        )
        is InstallRecipe.Download -> download(recipe, directory, indicator)
      }
      val executable = directory.resolve(recipe.executable)
      if (!Files.isRegularFile(executable)) throw ToolInstallException(CoreBundle.message("tool.install.no.executable", recipe.executable))
      if (!Files.isExecutable(executable)) NioFiles.setExecutable(executable)
      Files.delete(marker)
      return executable
    }
    catch (e: Throwable) {
      runCatching { NioFiles.deleteRecursively(directory) }
      throw e
    }
  }

  /** `go install` takes no changed source, also not with `-overlay`. So this builds a copy of the module. */
  private fun buildPatched(indicator: ProgressIndicator, directory: Path, go: Path, recipe: InstallRecipe.GoInstall, patch: InstallRecipe.GoPatch) {
    val source = directory.resolve("source")
    val answer = run(indicator, directory, go, "mod", "download", "-json", "${patch.root}@${patch.release}", environment = GO_ENVIRONMENT)
    val module = Path.of(JsonParser.parseString(answer).asJsonObject.get("Dir").asString)
    // The files of the module cache are read-only, so this makes new ones.
    Files.walk(module).use { files ->
      for (file in files) {
        val target = source.resolve(module.relativize(file).toString())
        if (Files.isDirectory(file)) Files.createDirectories(target) else Files.newInputStream(file).use { Files.copy(it, target) }
      }
    }
    val file = source.resolve(patch.file)
    val text = Files.readString(file)
    if (text.split(patch.old).size != 2) throw ToolInstallException(CoreBundle.message("tool.install.patch", patch.file))
    Files.writeString(file, text.replace(patch.old, patch.new))
    run(
      indicator, source, go, "build", "-o", directory.resolve(recipe.executable).toString(), "." + recipe.module.removePrefix(patch.root),
      environment = GO_ENVIRONMENT,
    )
    NioFiles.deleteRecursively(source)
  }

  /** Returns the tool that [recipe] needs. When that tool is missing and has an install, it installs the tool first. */
  private fun required(recipe: InstallRecipe, indicator: ProgressIndicator): Path {
    val id = recipe.requires ?: error("The recipe needs no tool")
    ToolLocator.find(id)?.let { return it }
    val missing = CoreBundle.message("tool.install.requires", id)
    val tool = ToolRegistry.find(id) ?: throw ToolInstallException(missing)
    val installer = installerOf(tool) ?: throw ToolInstallException(missing)
    val installerRecipe = installer.recipe ?: throw ToolInstallException(missing)
    val text = indicator.text
    indicator.text = CoreBundle.message("tool.install.progress", installer.displayName, installerRecipe.version)
    installNow(installer, installerRecipe, indicator)
    indicator.text = text
    return ToolLocator.find(tool) ?: throw ToolInstallException(missing)
  }

  private fun run(
    indicator: ProgressIndicator,
    directory: Path,
    executable: Path,
    vararg arguments: String,
    environment: Map<String, String> = emptyMap(),
  ): String {
    val commandLine = GeneralCommandLine(listOf(executable.toString()) + arguments)
      .withWorkingDirectory(directory)
      .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
      .withEnvironment(environment + ("PATH" to executable.parent.toString() + File.pathSeparator + ToolLocator.childPath()))
    indicator.text2 = commandLine.commandLineString
    val output = CapturingProcessHandler(commandLine).runProcessWithProgressIndicator(indicator)
    if (output.isCancelled) throw ProcessCanceledException()
    if (output.exitCode != 0) {
      val text = (output.stderr.ifBlank { output.stdout }).trim().takeLast(1000)
      throw ToolInstallException(CoreBundle.message("tool.install.exit.code", executable.fileName.toString(), output.exitCode, text))
    }
    return output.stdout
  }

  private fun download(recipe: InstallRecipe.Download, directory: Path, indicator: ProgressIndicator) {
    val file = directory.resolve(recipe.fileName)
    indicator.text2 = recipe.url
    // The download sets the fraction of the indicator. A large archive, for example the Flutter SDK, shows its progress.
    indicator.isIndeterminate = false
    HttpRequests.request(recipe.url).productNameAsUserAgent().saveToFile(file, indicator)
    indicator.isIndeterminate = true
    indicator.text2 = CoreBundle.message("tool.install.verifying", recipe.fileName)
    val expected = recipe.checksum.trim()
    val actual = checksum(file, if (expected.length == 128) "SHA-512" else "SHA-256")
    if (!actual.equals(expected, ignoreCase = true)) {
      throw ToolInstallException(CoreBundle.message("tool.install.checksum", recipe.fileName, expected, actual))
    }
    val decompressor = when (recipe.archive) {
      InstallRecipe.Archive.NONE -> return
      // The ZIP extensions keep the executable bits and the symbolic links, for example in the Flutter SDK.
      InstallRecipe.Archive.ZIP -> Decompressor.Zip(file).withZipExtensions()
      InstallRecipe.Archive.TAR -> Decompressor.Tar(file)
    }
    indicator.text2 = CoreBundle.message("tool.install.unpacking", recipe.fileName)
    decompressor.filter { indicator.checkCanceled(); true }.extract(directory)
    Files.delete(file)
  }

  private fun checksum(file: Path, algorithm: String): String {
    val digest = MessageDigest.getInstance(algorithm)
    DigestInputStream(Files.newInputStream(file), digest).use { it.transferTo(java.io.OutputStream.nullOutputStream()) }
    return HexFormat.of().formatHex(digest.digest())
  }

  private fun notify(project: Project?, @Nls content: String, type: NotificationType, @Nls actionText: String? = null, action: () -> Unit = {}) {
    val notification = NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP).createNotification(content, type)
    if (actionText != null) notification.addAction(NotificationAction.createSimpleExpiring(actionText, action))
    notification.notify(project)
  }

  private val LOG = logger<ToolInstaller>()
}

/** An install step failed. [message] is for the user. */
class ToolInstallException(@Nls message: String) : Exception(message)
