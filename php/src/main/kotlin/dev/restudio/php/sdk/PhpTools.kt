package dev.restudio.php.sdk

import dev.restudio.core.sdk.Tool
import dev.restudio.core.sdk.ToolProvider
import dev.restudio.core.sdk.install.InstallRecipe
import dev.restudio.php.PhpBundle

/**
 * The PHP language servers with their pinned versions.
 *
 * The IDE downloads the Phpactor PHAR on first use. npm installs Intelephense on first use. Intelephense needs Node.js, not PHP.
 * When this computer has no `php`, for example when PHP runs only in Docker, the pinned static PHP of
 * [dev.restudio.core.sdk.SdkTools.PHP] runs Phpactor, the run configurations and Composer.
 */
object PhpTools {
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
   * The `composer` command. The pinned version is the PHAR from getcomposer.org, with the SHA-256 that getcomposer.org
   * publishes. A `php` runs the PHAR ([PhpSdk.composerCommand]).
   */
  val COMPOSER: Tool = Tool(
    "composer",
    PhpBundle.message("tool.composer"),
    recipe = InstallRecipe.Download(
      url = "https://getcomposer.org/download/2.11.4/composer.phar",
      checksum = "564e8ef1c09f08d3e3244b652e61379ee5153a8ea014debce0490ac9f81ec8de",
      version = "2.11.4",
    ),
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

  /** The DAP server of vscode-php-debug. It is a script for `node`. The VSIX file is a ZIP archive. */
  val PHP_DEBUG: Tool = Tool(
    "php-debug",
    PhpBundle.message("tool.php.debug"),
    executable = "phpDebug.js",
    recipe = InstallRecipe.Download(
      url = "https://github.com/xdebug/vscode-php-debug/releases/download/v1.40.2/php-debug-1.40.2.vsix",
      checksum = "17631993fe800083a2fc89a6782c8bf58a79603ad201ddff60d9b59ba2345d5f",
      version = "1.40.2",
      executable = "extension/out/phpDebug.js",
      archive = InstallRecipe.Archive.ZIP,
    ),
  )
}

/** Registers [PhpTools] on the settings page ReStudio > Tools. */
class PhpToolProvider : ToolProvider {
  override fun tools(): List<Tool> = listOf(PhpTools.PHPACTOR, PhpTools.COMPOSER, PhpTools.INTELEPHENSE, PhpTools.PHPSTAN, PhpTools.PHP_DEBUG)
}
