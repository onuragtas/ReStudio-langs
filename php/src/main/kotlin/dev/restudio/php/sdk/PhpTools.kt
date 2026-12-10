package dev.restudio.php.sdk

import dev.restudio.core.sdk.Platform
import dev.restudio.core.sdk.Tool
import dev.restudio.core.sdk.ToolProvider
import dev.restudio.core.sdk.install.InstallRecipe
import dev.restudio.php.PhpBundle

/**
 * The PHP language servers with their pinned versions.
 *
 * The IDE downloads the Phpactor PHAR on first use. npm installs Intelephense on first use. Intelephense needs Node.js, not PHP.
 * [PHP_RUNTIME] runs Phpactor when this computer has no `php`, for example when PHP runs only in Docker.
 */
object PhpTools {
  private const val PHP_RUNTIME_VERSION = "8.5.8"

  /** The static PHP archives of static-php-cli. The archive has `php` at the root. */
  val PHP_RUNTIME_DOWNLOADS: Map<Platform, InstallRecipe.Download> = mapOf(
    Platform.MAC_ARM64 to phpRuntime("macos-aarch64", "cba9bd8b38b51ef2c7cebf02af689e4481bbd07f65edc0b63d3a43b04e0c9db7"),
    Platform.MAC_X64 to phpRuntime("macos-x86_64", "05751000c6643f82e8377ed19d55bc159f84bbed46ace1fcc6f62be9866c787c"),
    Platform.LINUX_ARM64 to phpRuntime("linux-aarch64", "af995ef6b3187b39932a00714dfb97e44bfa40a9243c4c29f61f19d583950753"),
    Platform.LINUX_X64 to phpRuntime("linux-x86_64", "517a18e0f0874de35669fe134eb3c52508e128a6d1da5bf890760cb800ada410"),
  )

  val PHPACTOR: Tool = Tool(
    "phpactor",
    PhpBundle.message("tool.phpactor"),
    recipe = InstallRecipe.Download(
      url = "https://github.com/phpactor/phpactor/releases/download/2026.10.07.0/phpactor.phar",
      checksum = "b28bf6166e016d539fc2f2aec18ef918b12590e436a6f1ccbdf30b5bbdbdb16b",
      version = "2026.10.07.0",
    ),
  )

  /**
   * A static PHP build from static-php-cli, only for Phpactor. It has its own ID, so that a run configuration still uses
   * the `php` of the user. Phpactor only reads the code, so the PHP version and extensions of the project do not matter.
   */
  val PHP_RUNTIME: Tool = Tool(
    "php-runtime",
    PhpBundle.message("tool.php.runtime"),
    executable = "php",
    recipe = InstallRecipe.forCurrentPlatform(PHP_RUNTIME_DOWNLOADS),
  )

  val INTELEPHENSE: Tool = Tool(
    "intelephense",
    PhpBundle.message("tool.intelephense"),
    recipe = InstallRecipe.Npm("intelephense", "1.18.5", "intelephense"),
  )

  /**
   * The PHPStan PHAR. The IDE uses it only when the project has no `vendor/bin/phpstan`.
   * The executable name is `phpstan`, so that a `phpstan` on the PATH also counts. [dev.restudio.php.analysis.PhpStanTool] runs a PHAR with PHP.
   */
  val PHPSTAN: Tool = Tool(
    "phpstan",
    PhpBundle.message("tool.phpstan"),
    recipe = InstallRecipe.Download(
      url = "https://github.com/phpstan/phpstan/releases/download/2.3.7/phpstan.phar",
      checksum = "87fa9aa451bb9b61d7c65d40ec7d14d5bab67e3ad74ce75a09b3140d6f22631a",
      version = "2.3.7",
    ),
  )

  private fun phpRuntime(name: String, checksum: String) = InstallRecipe.Download(
    url = "https://dl.static-php.dev/static-php-cli/common/php-$PHP_RUNTIME_VERSION-cli-$name.tar.gz",
    checksum = checksum,
    version = PHP_RUNTIME_VERSION,
    executable = "php",
    archive = InstallRecipe.Archive.TAR,
  )
}

/** Registers [PhpTools] on the ReStudio Tools settings page. */
class PhpToolProvider : ToolProvider {
  override fun tools(): List<Tool> = listOf(PhpTools.PHPACTOR, PhpTools.PHP_RUNTIME, PhpTools.INTELEPHENSE, PhpTools.PHPSTAN)
}
