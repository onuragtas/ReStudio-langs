package dev.restudio.data.ui

import com.intellij.driver.client.Driver
import com.intellij.driver.sdk.ui.ui
import com.intellij.ide.starter.di.di
import com.intellij.ide.starter.driver.engine.runIdeWithDriver
import com.intellij.ide.starter.ide.installer.ExistingIdeInstaller
import com.intellij.ide.starter.models.IdeInfo
import com.intellij.ide.starter.models.TestCase
import com.intellij.ide.starter.path.GlobalPaths
import com.intellij.ide.starter.plugins.PluginConfigurator
import com.intellij.ide.starter.project.LocalProjectInfo
import com.intellij.ide.starter.runner.Starter
import com.intellij.tools.ide.starter.product.idea.community.IdeaCommunity
import org.kodein.di.DI
import org.kodein.di.bindSingleton
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.minutes

/**
 * Starts a separate IDE with the built data plugin and gives the test a [Driver].
 *
 * The IDE is a copy of the local fork build. It has its own config and system folders under `build/ui-test`.
 * The robot sends input events into the IDE event queue, so the test does not move the real mouse.
 */
object UiTestIde {
  /** The root folder for the IDE copy, the logs and the screenshots. */
  val outDir: Path = Path(System.getProperty("restudio.uiTest.out") ?: "build/ui-test").toAbsolutePath()

  /** The folder for the failure screenshots. */
  val screenshotDir: Path get() = outDir.resolve("screenshots").createDirectories()

  /** True when `-Prestudio.data.docker=true` is set. The Redis scenarios run only then. */
  val docker: Boolean get() = System.getProperty("restudio.data.docker").toBoolean()

  private val idePath: Path = Path(requireNotNull(System.getProperty("restudio.uiTest.idePath")) {
    "Run the UI tests with ./gradlew :data:uiTest"
  })

  /** The archives of the plugins of this commit. The path separator of the system is between them. */
  private val pluginPaths: List<Path> =
    requireNotNull(System.getProperty("path.to.build.plugin")).split(File.pathSeparator).map(::Path)

  init {
    val root = outDir
    di = DI {
      extend(di)
      bindSingleton<GlobalPaths>(overrides = true) { object : GlobalPaths(root) {} }
    }
  }

  /** Makes an empty project folder for the IDE to open. */
  fun newProject(name: String): Path {
    val dir = outDir.resolve("projects").createDirectories()
    val project = Files.createTempDirectory(dir, name)
    project.resolve("README.txt").writeText("ReStudio data UI test project.\n")
    return project
  }

  /**
   * Starts the IDE with [projectDir], runs [block] and closes the IDE.
   * When [block] fails, the test saves a screenshot under `build/ui-test/screenshots`.
   */
  fun run(
    testName: String,
    projectDir: Path,
    connections: List<SeedConnection> = emptyList(),
    /** The application settings of `PropertiesComponent`, such as the AI settings. */
    properties: Map<String, String> = emptyMap(),
    block: Driver.() -> Unit,
  ) {
    val ide = IdeInfo.IdeaCommunity.copy(getInstaller = { ExistingIdeInstaller(idePath) })
    val context = Starter.newContext(testName, TestCase(ide, LocalProjectInfo(projectDir)))
    pluginPaths.forEach { PluginConfigurator(context).installPluginFromPath(it) }
    SeedConnection.writeConfig(context.paths.configDir, connections)
    if (properties.isNotEmpty()) {
      // The IDE keeps the application PropertiesComponent as JSON in the component PropertyService.
      val json = com.google.gson.JsonObject().apply {
        add("keyToString", com.google.gson.JsonObject().apply { properties.forEach { (key, value) -> addProperty(key, value) } })
      }
      context.paths.configDir.resolve("options").createDirectories().resolve("other.xml")
        .writeText("<application>\n  <component name=\"PropertyService\"><![CDATA[$json]]></component>\n</application>\n")
    }
    context.applyVMOptionsPatch {
      addSystemProperty("driver.robot.use.input.events", "true")
      addSystemProperty("ide.show.tips.on.startup.default.value", "false")
      // The test IDE must not look for ReStudio plugin updates on the network.
      addSystemProperty("restudio.plugin.updates", "false")
      addSystemProperty("idea.trust.all.projects", "true")
      addSystemProperty("debugger.mayBringFrameToFrontOnBreakpoint", "false")
      // In the integration test mode, a listener of the performance plugin reads under the lock of the highlighting. This
      // stopped the IDE for ever (WaitForFinishedCodeAnalysisListener). The tests do not wait for the highlighting.
      addSystemProperty("idea.is.integration.test", "false")
      // The log has the messages of the language servers (restudio-lsp/ in the log folder).
      addSystemProperty("idea.log.debug.categories", "dev.restudio")
    }
    context.runIdeWithDriver(runTimeout = 30.minutes).useDriverAndCloseIde {
      try {
        block()
      }
      catch (e: Throwable) {
        runCatching { takeScreenshot(screenshotDir.resolve(testName).createDirectories().toString()) }
          .onFailure(e::addSuppressed)
        // This picture does not need the screen recording permission of macOS.
        runCatching { ScreenReference.paint(ui.x("//div[@class='IdeFrameImpl']//div[@class='IdeRootPane']"), screenshotDir.resolve(testName).resolve("window.png")) }
          .onFailure(e::addSuppressed)
        throw e
      }
    }
  }
}
