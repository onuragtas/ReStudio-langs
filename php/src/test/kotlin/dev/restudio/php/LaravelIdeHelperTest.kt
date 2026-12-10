package dev.restudio.php

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.php.docker.PhpDockerTarget
import dev.restudio.php.laravel.LaravelIdeHelper

class LaravelIdeHelperTest : BasePlatformTestCase() {
  private val laravelComposer = """{"require": {"php": "^8.3", "laravel/framework": "^13.17"}, "require-dev": {"phpunit/phpunit": "^12"}}"""

  fun `test a Laravel project needs artisan and laravel framework`() {
    myFixture.addFileToProject("app/artisan", "#!/usr/bin/env php\n")
    myFixture.addFileToProject("app/composer.json", laravelComposer)
    myFixture.addFileToProject("lib/composer.json", """{"require": {"symfony/console": "^7"}}""")
    myFixture.addFileToProject("lib/artisan", "")
    myFixture.addFileToProject("other/composer.json", laravelComposer)
    val src = myFixture.findFileInTempDir(".")
    assertTrue(LaravelIdeHelper.isLaravelRoot(src.findChild("app")!!))
    assertFalse(LaravelIdeHelper.isLaravelRoot(src.findChild("lib")!!))
    assertFalse(LaravelIdeHelper.isLaravelRoot(src.findChild("other")!!))
  }

  fun `test the helper file and the package are found`() {
    myFixture.addFileToProject("app/artisan", "")
    myFixture.addFileToProject("app/composer.json", laravelComposer)
    val root = myFixture.findFileInTempDir("app")
    assertTrue(LaravelIdeHelper.isMissing(root))
    assertFalse(LaravelIdeHelper.isInstalled(root))
    myFixture.addFileToProject("app/_ide_helper.php", "<?php\n")
    myFixture.addFileToProject("app/vendor/barryvdh/laravel-ide-helper/composer.json", "{}")
    assertFalse(LaravelIdeHelper.isMissing(root))
    assertTrue(LaravelIdeHelper.isInstalled(root))
  }

  fun `test composer json requirements`() {
    assertTrue(LaravelIdeHelper.requiresLaravel(laravelComposer))
    assertFalse(LaravelIdeHelper.requiresLaravel("""{"require": {"illuminate/support": "^13"}}"""))
    assertFalse(LaravelIdeHelper.requiresLaravel("not json"))
    assertTrue(LaravelIdeHelper.requiresIdeHelper("""{"require-dev": {"barryvdh/laravel-ide-helper": "^3.8"}}"""))
  }

  fun `test the commands add the package only when it is missing`() {
    assertEquals(
      listOf(
        listOf("composer", "require", "--dev", "--no-interaction", "barryvdh/laravel-ide-helper"),
        listOf("php", "-d", "memory_limit=-1", "artisan", "ide-helper:generate"),
        listOf("php", "-d", "memory_limit=-1", "artisan", "ide-helper:meta"),
      ),
      LaravelIdeHelper.commands(installed = false),
    )
    assertEquals(2, LaravelIdeHelper.commands(installed = true).size)
  }

  fun `test the commands run with the host tools or in the container`() {
    val generate = listOf("php", "artisan", "ide-helper:generate")
    assertEquals(listOf("/usr/bin/php", "artisan", "ide-helper:generate"), LaravelIdeHelper.hostCommand(generate, "/usr/bin/php", null))
    assertNull(LaravelIdeHelper.hostCommand(LaravelIdeHelper.commands(false).first(), "/usr/bin/php", null))
    assertEquals(
      listOf("/usr/bin/php", "/tools/composer.phar", "require", "--dev", "--no-interaction", "barryvdh/laravel-ide-helper"),
      LaravelIdeHelper.hostCommand(LaravelIdeHelper.commands(false).first(), null, listOf("/usr/bin/php", "/tools/composer.phar")),
    )
    val target = PhpDockerTarget("api", "/Users/me/app", "/var/www/html")
    assertEquals(
      listOf("docker", "exec", "-w", "/var/www/html", "api", "php", "artisan", "ide-helper:generate"),
      LaravelIdeHelper.dockerCommand("docker", target, "/var/www/html", generate),
    )
  }
}
