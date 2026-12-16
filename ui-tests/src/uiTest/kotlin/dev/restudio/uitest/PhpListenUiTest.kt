package dev.restudio.uitest

import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.toggleLineBreakpoint
import com.intellij.driver.sdk.ui.components.elements.JTreeUiComponent
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.waitForProjectOpen
import dev.restudio.data.ui.ScreenReference
import dev.restudio.data.ui.UiTestIde
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Debugs a PHP program that the IDE did not start, as PhpStorm does with "Start Listening for PHP Debug Connections".
 * An other directory is the server, so a breakpoint works only with the path mapping of the settings.
 */
class PhpListenUiTest {
  @Test
  fun listen() {
    val server = Files.createTempDirectory("restudio-server").toRealPath()
    val port = ServerSocket(0).use { it.localPort }
    server.writeFiles(mapOf("public/index.php" to SCRIPT))
    val project = UiTestIde.newProject("php-listen").writeFiles(mapOf(
      "composer.json" to """{"name": "example/shop"}""",
      "public/index.php" to SCRIPT,
      ".idea/php-servers.xml" to """
<?xml version="1.0" encoding="UTF-8"?>
<project version="4">
  <component name="RestudioPhpServers">
    <servers><server name="shop" host="shop.test" port="8080" useMappings="true" shared="true">
      <mappings>
        <mapping local="${'$'}PROJECT_DIR${'$'}" remote="$server" />
      </mappings>
    </server></servers>
  </component>
</project>
""",
      ".idea/workspace.xml" to """
<?xml version="1.0" encoding="UTF-8"?>
<project version="4">
  <component name="RestudioPhpDebug">
    <option name="listening" value="true" />
    <option name="ports" value="$port" />
  </component>
</project>
""",
    ))
    UiTestIde.run("php-listen", project) {
      waitForProjectOpen(3.minutes)
      checks("php-listen") {
        val line = open("public/index.php").getLineNumber("echo \$total")
        val stop = Place("index.php", line)
        val before = breakpointCount()
        toggleLineBreakpoint("public/index.php", line - 1)
        // Without a breakpoint, a request runs without the debugger.
        waitFor("The debugger has the breakpoint", 30.seconds) { breakpointCount() > before }
        waitFor("The IDE listens", 1.minutes) { runCatching { java.net.Socket("127.0.0.1", port).close() }.isSuccess }
        // Two requests: the second one goes to the session of the first one.
        for (i in 1..2) check("request $i stops at the breakpoint of the project") {
          val php = php(server, port, "shop")
          waitFor("The program stops at $stop", 1.minutes, interval = 500.milliseconds, getter = { suspendedAt() }, checker = { it == stop })
          clickDebugButton("Resume Program")
          expect("7", output(php), "The output")
        }
        check("two simultaneous requests have two sessions") {
          val requests = List(2) { php(server, port, "shop") }
          waitFor("Two sessions stop", 1.minutes, interval = 500.milliseconds, getter = {
            withContext(OnDispatcher.EDT) { debugSessions().filter { it.isSuspended() }.map { it.getSessionName() }.sorted() }
          }, checker = { it == listOf("shop", "shop (2)") })
          paintWindows("php-listen-two-requests")
          withContext(OnDispatcher.EDT) { debugSessions().forEach { it.resume() } }
          for (request in requests) expect("7", output(request), "The output")
        }
        check("an unknown server shows a notification, and the request runs") {
          expect("7", output(php(server, port, "other")), "The output")
          waitFor("The notification names the server", 20.seconds, getter = { notifications() }, checker = { all -> all.any { "'other'" in it } })
        }
        check("the settings have the pages Debug and Servers") {
          // Without a component, the action shows the settings of new projects.
          open("public/index.php").action("ShowSettings")
          val tree = ui.x("$SETTINGS//div[@accessiblename='Settings categories']", JTreeUiComponent::class.java)
          waitFor("The settings open", 30.seconds) { tree.present() }
          for (page in listOf("Debug", "Servers")) {
            tree.clickPath("ReStudio", "PHP", page, fullMatch = true)
            Thread.sleep(2000)
            ScreenReference.paint(ui.x(SETTINGS), UiTestIde.screenshotDir.resolve("php-listen-settings-$page.png"))
          }
          val text = ui.x(SETTINGS).getAllTexts().joinToString(" ") { it.text }
          for (part in listOf("shop.test", "Absolute path on the server", server.toString().take(10))) if (part !in text) error("The page Servers has no '$part': $text")
        }
      }
    }
  }

  private fun php(server: Path, port: Int, name: String): Process =
    ProcessBuilder("php", "-dxdebug.mode=debug", "-dxdebug.start_with_request=yes", "-dxdebug.client_host=127.0.0.1", "-dxdebug.client_port=$port", "$server/public/index.php")
      .apply { environment()["PHP_IDE_CONFIG"] = "serverName=$name" }
      .redirectError(ProcessBuilder.Redirect.DISCARD).start()

  private fun output(php: Process): String {
    if (!php.waitFor(40, TimeUnit.SECONDS)) {
      php.destroyForcibly()
      error("PHP does not end")
    }
    return php.inputStream.readAllBytes().decodeToString().trim()
  }

  private companion object {
    const val SETTINGS = "//div[@class='SettingsEditor']"

    val SCRIPT = """
<?php

${'$'}prices = [5, 2];
${'$'}total = array_sum(${'$'}prices);
echo ${'$'}total;
"""
  }
}
