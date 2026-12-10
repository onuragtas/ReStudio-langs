package dev.restudio.php

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.core.sdk.SdkTools
import dev.restudio.core.sdk.ToolRegistry
import dev.restudio.core.sdk.install.InstallRecipe
import dev.restudio.core.sdk.install.ToolInstaller
import dev.restudio.php.sdk.PhpSdk
import dev.restudio.php.sdk.PhpTools
import java.nio.file.Path

class PhpToolsTest : BasePlatformTestCase() {
  fun `test php and composer are registered tools with an install`() {
    assertSame(SdkTools.PHP, ToolRegistry.find("php"))
    assertSame(PhpTools.COMPOSER, ToolRegistry.find("composer"))
    assertNull(ToolRegistry.find("php-runtime"))
    assertSame(SdkTools.PHP, ToolInstaller.installerOf(SdkTools.PHP))
    assertSame(PhpTools.COMPOSER, ToolInstaller.installerOf(PhpTools.COMPOSER))
  }

  fun `test Composer is a pinned PHAR`() {
    val recipe = PhpTools.COMPOSER.recipe as InstallRecipe.Download
    assertEquals(InstallRecipe.Archive.NONE, recipe.archive)
    assertEquals("composer.phar", recipe.executable)
    assertEquals("https://getcomposer.org/download/${recipe.version}/composer.phar", recipe.url)
    assertEquals(64, recipe.checksum.length)
  }

  fun `test the given PHP runs the Phpactor PHAR`() {
    val phar = Path.of("/tools/phpactor/phpactor.phar")
    val php = Path.of("/tools/php-runtime/8.5.8/php")
    assertEquals(listOf(php.toString(), phar.toString()), PhpSdk.phpactorCommand(phar, php))
  }
}
