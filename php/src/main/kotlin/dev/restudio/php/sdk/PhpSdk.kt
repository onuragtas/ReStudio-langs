package dev.restudio.php.sdk

import com.intellij.execution.ExecutionException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import dev.restudio.core.sdk.SdkTools
import dev.restudio.core.sdk.ToolLocator
import dev.restudio.core.sdk.install.ToolInstaller
import dev.restudio.php.PhpBundle
import java.nio.file.Files
import java.nio.file.Path

/** Finds PHP and the PHP tools: the language servers, the php-debug adapter, Node.js for it and the Composer tools. */
object PhpSdk {
  private val tools: Path = Path.of(System.getProperty("user.home"), ".restudio-dev/tools")

  /**
   * The `php` of the user, else the pinned static PHP. When both are missing, the static PHP installs in the background,
   * and the result is `null` until the install ends.
   */
  fun php(project: Project? = null): Path? = ToolInstaller.findOrInstall(project, SdkTools.PHP)

  /** Returns [php] for a run configuration. When PHP is missing, it stops the run with a message that tells why. */
  fun requirePhp(project: Project?): Path = php(project) ?: throw ExecutionException(
    if (ToolInstaller.installerOf(SdkTools.PHP) != null) PhpBundle.message("php.installing") else PhpBundle.message("php.not.found"),
  )

  fun node(): Path? = ToolLocator.find("node")

  /**
   * The command that starts Phpactor at [path]. [php] runs a PHAR file.
   * When [path] is `null`, the command is `phpactor`, and the start fails with a clear error.
   */
  fun phpactorCommand(path: Path?, php: Path? = php()): List<String> = when {
    path == null -> listOf(PhpTools.PHPACTOR.executable)
    path.fileName.toString().endsWith(".phar") -> listOf(php?.toString() ?: "php", path.toString())
    else -> listOf(path.toString())
  }

  /** Intelephense as [ToolLocator] finds it: the user override, the pinned version or the PATH. */
  fun intelephense(): Path? = ToolLocator.find(PhpTools.INTELEPHENSE)

  /**
   * The command that starts Composer. When `composer` or `php` is missing, it installs the pinned version first.
   * Call it only in a background thread. The result is `null` when this computer has no install for a missing part.
   */
  fun composerCommand(indicator: ProgressIndicator): List<String>? {
    val composer = ToolInstaller.findOrInstallNow(PhpTools.COMPOSER, indicator) ?: return null
    if (!composer.fileName.toString().endsWith(".phar")) return listOf(composer.toString())
    val php = ToolInstaller.findOrInstallNow(SdkTools.PHP, indicator) ?: return null
    return listOf(php.toString(), composer.toString())
  }

  /** The script `vendor/bin/<name>` of the Composer project in [root], or `null` when the package is not installed. */
  fun vendorBinary(root: VirtualFile, name: String): VirtualFile? = root.findFileByRelativePath("vendor/bin/$name")?.takeIf { !it.isDirectory }

  /** The vscode-php-debug adapter script in the newest `~/.restudio-dev/tools/php-debug/<version>`. */
  fun phpDebugAdapter(): Path? = newest("php-debug", "vsix/extension/out/phpDebug.js")

  /** The nearest directory with `composer.json` at or above [file]. */
  fun composerRoot(file: VirtualFile): VirtualFile? =
    generateSequence(if (file.isDirectory) file else file.parent) { it.parent }.firstOrNull { it.findChild("composer.json") != null }

  /** The child PATH, so that a PHP script finds `composer` and Node.js finds itself when the IDE starts from the Dock. */
  fun environment(): Map<String, String> = mapOf("PATH" to ToolLocator.childPath())

  private fun newest(tool: String, file: String): Path? {
    val directory = tools.resolve(tool)
    if (!Files.isDirectory(directory)) return null
    return Files.list(directory).use { versions ->
      versions.sorted(Comparator.reverseOrder()).map { it.resolve(file) }.filter { Files.isRegularFile(it) }.findFirst().orElse(null)
    }
  }
}
