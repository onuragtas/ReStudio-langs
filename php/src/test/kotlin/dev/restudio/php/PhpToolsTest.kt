package dev.restudio.php

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.core.sdk.Platform
import dev.restudio.core.sdk.SdkTools
import dev.restudio.core.sdk.ToolRegistry
import dev.restudio.core.sdk.install.InstallRecipe
import dev.restudio.php.sdk.PhpSdk
import dev.restudio.php.sdk.PhpTools
import java.nio.file.Path

class PhpToolsTest : BasePlatformTestCase() {
  fun `test the php ID stays the php of the user`() {
    assertSame(SdkTools.PHP, ToolRegistry.find("php"))
    assertSame(PhpTools.PHP_RUNTIME, ToolRegistry.find("php-runtime"))
  }

  fun `test the static PHP comes as a pinned archive for each platform`() {
    assertEquals(Platform.entries.toSet(), PhpTools.PHP_RUNTIME_DOWNLOADS.keys)
    PhpTools.PHP_RUNTIME_DOWNLOADS.values.forEach { recipe ->
      assertEquals(InstallRecipe.Archive.TAR, recipe.archive)
      assertEquals("php", recipe.executable)
    }
    assertTrue(PhpTools.PHP_RUNTIME_DOWNLOADS.getValue(Platform.MAC_ARM64).url.endsWith("-cli-macos-aarch64.tar.gz"))
  }

  fun `test the given PHP runs the Phpactor PHAR`() {
    val phar = Path.of("/tools/phpactor/phpactor.phar")
    val php = Path.of("/tools/php-runtime/8.5.8/php")
    assertEquals(listOf(php.toString(), phar.toString()), PhpSdk.phpactorCommand(phar, php))
  }
}
