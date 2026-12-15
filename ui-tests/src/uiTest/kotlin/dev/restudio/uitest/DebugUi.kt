package dev.restudio.uitest

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.client.service
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.Project
import com.intellij.driver.sdk.VirtualFile
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.ui.components.common.GutterUiComponent
import com.intellij.driver.sdk.ui.components.common.gutter
import com.intellij.driver.sdk.ui.components.common.JEditorUiComponent
import com.intellij.driver.sdk.ui.components.elements.JTreeUiComponent
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The steps of the run and debug tests. */

private const val DEBUGGER = "com.intellij/intellij.platform.debugger"

@Remote("com.intellij.xdebugger.XDebuggerManager", plugin = DEBUGGER)
interface XDebuggerManager {
  fun getCurrentSession(): XDebugSession?
}

@Remote("com.intellij.xdebugger.XDebugSession", plugin = DEBUGGER)
interface XDebugSession {
  fun isSuspended(): Boolean
  fun isStopped(): Boolean
  fun areBreakpointsMuted(): Boolean
  fun getCurrentPosition(): XSourcePosition?
}

@Remote("com.intellij.xdebugger.XSourcePosition", plugin = DEBUGGER)
interface XSourcePosition {
  fun getFile(): VirtualFile
  fun getLine(): Int
}

fun Driver.debugSession(): XDebugSession? = service<XDebuggerManager>(singleProject()).getCurrentSession()

/** The place where the program stands, or null while it runs. */
fun Driver.suspendedAt(): Place? = withContext(OnDispatcher.EDT) {
  debugSession()?.takeIf { it.isSuspended() }?.getCurrentPosition()?.let { Place(it.getFile().getName(), it.getLine() + 1) }
}

/** The gutter of the open file. The consoles have a gutter too. */
private fun Driver.editorGutter() = ui.gutter("//div[@class='EditorTabs']//div[@class='EditorGutterComponentImpl']")

/** The lines (from 1) that have the run icon in the gutter of the selected editor. */
fun Driver.runIcons(): List<Int> =
  editorGutter().icons.filter { "run" in it.fileName() }.map { it.line + 1 }

/** Clicks the run icon on [line] and the item of the menu that starts with [item], for example "Debug". */
fun Driver.clickRunIcon(line: Int, item: String) {
  val gutter = editorGutter()
  val icon = waitFor("Line $line has a run icon", 60.seconds, getter = {
    gutter.icons.firstOrNull { it.line + 1 == line && "run" in it.fileName() }
  }, checker = { it != null })!!
  gutter.postClick(icon.location)
  clickInPopup(item) { it.startsWith(item) }
}

/** Clicks the toolbar button [name] of the debugger. */
fun Driver.clickDebugButton(name: String) {
  val button = ui.xx("//div[(@class='ActionButton' or @class='MyActionButton') and @accessiblename='$name']").list().firstOrNull() ?: error("No button '$name'")
  button.postClick(button.component.let { java.awt.Point(it.width / 2, it.height / 2) })
}

fun Driver.waitForStop(place: Place) =
  waitFor("The program stops at $place", 3.minutes, getter = { suspendedAt() }, checker = { it == place })

/** The text of the consoles. */
fun Driver.consoleText(): String =
  ui.xx("//div[@class='ConsoleViewImpl' or @class='DAPConsoleView' or contains(@class, 'ConsoleView')]//div[@class='EditorComponentImpl']", JEditorUiComponent::class.java)
    .list().joinToString("\n") { it.text }

/** Opens the groups of the variables, for example "Locals", and gives the variables and their values. */
fun Driver.variables(): String =
  ui.xx("//div[@class='XDebuggerTree']", JTreeUiComponent::class.java).list().joinToString(" ") { tree ->
    runCatching { tree.expandAll() }
    tree.getAllTexts().joinToString(" ") { it.text }
  }

/** The file name of the icon. It is empty for an icon without a file. */
private fun GutterUiComponent.GutterIcon.fileName(): String = runCatching { getIconPath() }.getOrDefault("").substringAfterLast('/').lowercase()
