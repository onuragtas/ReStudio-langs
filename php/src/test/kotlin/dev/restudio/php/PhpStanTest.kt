package dev.restudio.php

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.core.sdk.ToolRegistry
import dev.restudio.core.sdk.install.InstallRecipe
import dev.restudio.php.analysis.PhpStanAnnotator
import dev.restudio.php.analysis.PhpStanCommand
import dev.restudio.php.analysis.PhpStanProblem
import dev.restudio.php.analysis.PhpStanReport
import dev.restudio.php.sdk.PhpTools
import java.nio.file.Path

class PhpStanTest : BasePlatformTestCase() {
  fun `test the plugin registers the pinned PHPStan PHAR`() {
    assertSame(PhpTools.PHPSTAN, ToolRegistry.find("phpstan"))
    val recipe = PhpTools.PHPSTAN.recipe as InstallRecipe.Download
    assertEquals(64, recipe.checksum.length)
    assertEquals("phpstan.phar", recipe.executable)
    assertTrue(recipe.url, recipe.url.endsWith("/${recipe.version}/phpstan.phar"))
  }

  /** The output of PHPStan 2.3.7 on testdata/php at level 5, from a real run. */
  fun `test the parser reads the usual JSON shape`() {
    val output = """
      {"totals":{"errors":0,"file_errors":2},"files":{"/p/routes/console.php":{"errors":1,"messages":[
      {"message":"Undefined variable: ${'$'}this","line":7,"ignorable":true,"identifier":"variable.undefined"}]},
      "/p/app/Models/User.php":{"errors":1,"messages":[{"message":"Method App\\Models\\User::casts() should return array.","line":40,
      "ignorable":true,"tip":"Learn more","identifier":"return.type"}]}},"errors":[]}
    """.trimIndent()
    val report = PhpStanReport.parse(output)!!
    assertEquals(listOf("/p/routes/console.php", "/p/app/Models/User.php"), report.files.keys.toList())
    assertEquals(PhpStanProblem(7, "Undefined variable: \$this", "variable.undefined", null), report.files["/p/routes/console.php"]!!.single())
    assertEquals(PhpStanProblem(40, "Method App\\Models\\User::casts() should return array.", "return.type", "Learn more"), report.files["/p/app/Models/User.php"]!!.single())
    assertEmpty(report.errors)
  }

  /** PHPStan 2.3 writes this shape when it finds the environment variable of an AI agent, for example `CLAUDECODE`. */
  fun `test the parser reads the agent JSON shape`() {
    val output = """{"tool":"phpstan","result":"failed","errors":1,"error_details":{"/p/routes/console.php":[{"line":7,"message":"Undefined variable: ${'$'}this","identifier":"variable.undefined"}]},"instructions":"Fix it."}"""
    val report = PhpStanReport.parse(output)!!
    assertEquals(PhpStanProblem(7, "Undefined variable: \$this", "variable.undefined", null), report.files["/p/routes/console.php"]!!.single())
    assertEmpty(report.errors)
  }

  fun `test the parser keeps the errors without a file and removes the trait context`() {
    val output = """
      Note: Using configuration file /p/phpstan.neon.
      {"totals":{"errors":1,"file_errors":1},"files":{"/p/app/HasName.php (in context of class App\\User)":{"errors":1,"messages":[
      {"message":"Bad","line":3,"ignorable":true}]}},"errors":["Ignored error pattern #x# was not matched."]}
    """.trimIndent()
    val report = PhpStanReport.parse(output)!!
    assertEquals(listOf("/p/app/HasName.php"), report.files.keys.toList())
    assertEquals(PhpStanProblem(3, "Bad", null, null), report.files.values.single().single())
    assertEquals(listOf("Ignored error pattern #x# was not matched."), report.errors)
  }

  fun `test the parser rejects an output without JSON`() {
    assertNull(PhpStanReport.parse(""))
    assertNull(PhpStanReport.parse("PHP Fatal error: Allowed memory size exhausted"))
    assertNull(PhpStanReport.parse("{not json}"))
  }

  fun `test the arguments use the configuration file or the level`() {
    assertEquals(
      listOf("analyse", "--error-format=json", "--no-progress", "--no-interaction", "--memory-limit=2G", "--configuration=phpstan.neon", "app/User.php"),
      PhpStanCommand.arguments("phpstan.neon", 5, listOf("app/User.php")),
    )
    assertEquals(
      listOf("analyse", "--error-format=json", "--no-progress", "--no-interaction", "--memory-limit=2G", "--level=5", "app", "database"),
      PhpStanCommand.arguments(null, 5, listOf("app", "database")),
    )
    assertTrue("--level=10" in PhpStanCommand.arguments(null, 42, listOf("app")))
  }

  fun `test PHP runs a PHAR and the Composer proxy, and an other script starts by itself`() {
    assertEquals(listOf("/usr/bin/php", "/p/vendor/bin/phpstan"), PhpStanCommand.hostTool("/usr/bin/php", Path.of("/p/vendor/bin/phpstan")))
    assertEquals(listOf("/usr/bin/php", "/t/phpstan/2.3.7/phpstan.phar"), PhpStanCommand.hostTool("/usr/bin/php", Path.of("/t/phpstan/2.3.7/phpstan.phar")))
    assertEquals(listOf("/opt/homebrew/bin/phpstan"), PhpStanCommand.hostTool("/usr/bin/php", Path.of("/opt/homebrew/bin/phpstan")))
  }

  fun `test the Docker command runs PHPStan with the PHP of the container`() {
    assertEquals(
      listOf("docker", "exec", "-i", "-w", "/var/www/html", "api", "php", "/tmp/restudio-phpstan-2.3.7.phar"),
      PhpStanCommand.dockerTool("docker", "api", "/var/www/html", PhpStanCommand.pharInContainer("2.3.7")),
    )
  }

  fun `test the environment has no variables of an AI agent`() {
    val environment = PhpStanCommand.environment(mapOf("HOME" to "/h", "CLAUDECODE" to "1", "AI_AGENT" to "x", "PATH" to "/bin"), mapOf("PATH" to "/usr/bin"))
    assertEquals(mapOf("HOME" to "/h", "PATH" to "/usr/bin"), environment)
  }

  fun `test the annotation covers the line without the indent`() {
    val text = "<?php\n    \$a = 1;  \n\n"
    val start = text.indexOf("    ")
    val end = text.indexOf('\n', start)
    assertEquals("\$a = 1;", PhpStanAnnotator.lineRange(text, start, end).substring(text))
    val empty = text.lastIndexOf('\n')
    assertEquals(empty, PhpStanAnnotator.lineRange(text, empty, empty).startOffset)
  }

  fun `test the annotation names PHPStan and the identifier`() {
    assertEquals("PHPStan: Bad (return.type)", PhpStanAnnotator.message(PhpStanProblem(1, "Bad", "return.type", null)))
    assertEquals("PHPStan: Bad", PhpStanAnnotator.message(PhpStanProblem(1, "Bad", null, null)))
  }
}
