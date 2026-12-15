package dev.restudio.uitest

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.client.service
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.ui.components.UiComponent
import com.intellij.driver.sdk.ui.components.common.JEditorUiComponent
import com.intellij.driver.sdk.ui.components.elements.JTreeUiComponent
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import java.awt.Point
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The steps for the project view, the dialogs and the tool windows that the tests of the projects share. */

private val MADE_FOLDERS = setOf("bin", "obj", "build", "gradle", ".gradle", ".idea", "node_modules", "vendor")

/** Copies the sample [name] of `testdata/` without the folders that a build makes. */
fun Path.copySample(name: String): Path = apply {
  val from = Path.of(System.getProperty("restudio.uiTest.testdata")).resolve(name)
  Files.walk(from).use { files ->
    for (file in files) {
      val path = from.relativize(file)
      if (file.isDirectory() || path.any { it.name in MADE_FOLDERS }) continue
      Files.createDirectories(resolve(path).parent)
      Files.copy(file, resolve(path))
    }
  }
}

@Remote("com.intellij.ide.projectView.ProjectView")
interface RemoteProjectView {
  fun changeView(id: String)
}

fun Driver.showProjectView(id: String) = withContext(OnDispatcher.EDT) { service<RemoteProjectView>(singleProject()).changeView(id) }

/** The texts of [this] by line, from the top to the bottom. A component can paint one line in parts. */
fun UiComponent.lines(): List<String> =
  getAllTexts().groupBy { it.point.y }.toSortedMap().values.map { row -> row.sortedBy { it.point.x }.joinToString("") { it.text } }

fun Driver.tree(condition: String): JTreeUiComponent = ui.x("//div[$condition]", JTreeUiComponent::class.java)

fun Driver.projectTree(): JTreeUiComponent = tree("contains(@class, 'ProjectViewTree')")

/** Waits until the text of the components at [xpath] has each one of [texts]. */
fun Driver.waitForText(xpath: String, vararg texts: String, timeout: Duration = 60.seconds) {
  waitFor("The text has ${texts.toList()}", timeout, interval = 500.milliseconds, getter = {
    ui.xx(xpath).list().joinToString(" ") { found -> runCatching { found.getAllTexts().joinToString(" ") { it.text } }.getOrDefault("") }
  }, checker = { shown -> texts.all { it.compact() in shown.compact() } })
}

const val DIALOG = "//div[@class='MyDialog' or @class='FloatDialog']"

fun UiComponent.clickMiddle() = postClick(Point(component.width / 2, component.height / 2))

/** Clicks the button [text] of the open dialog. */
fun Driver.clickDialogButton(text: String) =
  ui.x("$DIALOG//div[contains(@class, 'Button') and @visible_text='$text']").clickMiddle()

/** Renames the element at the caret with the dialog. */
fun Driver.rename(editor: JEditorUiComponent, newName: String) {
  editor.action("RenameElement")
  val field = ui.x("$DIALOG//div[@class='EditorComponentImpl']", JEditorUiComponent::class.java)
  waitFor("The rename dialog opens", 30.seconds) { field.present() }
  field.text = newName
  clickDialogButton("Refactor")
  waitFor("The rename dialog closes", 30.seconds) { !field.present() }
}

/** The IDE reads the files again. A window in the background does not do this by itself. */
fun Driver.readFilesAgain() = invokeAction("Synchronize", now = false)

@Remote("com.intellij.openapi.wm.ToolWindowManager")
interface RemoteToolWindows {
  fun getToolWindow(id: String): RemoteToolWindow?
}

@Remote("com.intellij.openapi.wm.ToolWindow")
interface RemoteToolWindow {
  fun show()
}

fun Driver.showToolWindow(id: String) = withContext(OnDispatcher.EDT) {
  checkNotNull(service<RemoteToolWindows>(singleProject()).getToolWindow(id)) { "No tool window $id" }.show()
}

@Remote("com.intellij.execution.RunManager")
interface RemoteRunManager {
  fun getSelectedConfiguration(): RemoteRunSettings?
}

@Remote("com.intellij.execution.RunnerAndConfigurationSettings")
interface RemoteRunSettings {
  fun getName(): String
}

/** The name of the run configuration in the toolbar, or an empty text. */
fun Driver.selectedRunConfiguration(): String = withContext(OnDispatcher.EDT) {
  service<RemoteRunManager>(singleProject()).getSelectedConfiguration()?.getName().orEmpty()
}
