package dev.restudio.uitest

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.client.service
import com.intellij.driver.client.utility
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.Project
import com.intellij.driver.sdk.VirtualFile
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.toggleLineBreakpoint
import com.intellij.driver.sdk.ui.components.common.GutterUiComponent
import com.intellij.driver.sdk.ui.components.common.gutter
import com.intellij.driver.sdk.ui.components.common.JEditorUiComponent
import com.intellij.driver.sdk.ui.components.elements.JTreeUiComponent
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The steps of the run and debug tests. */

private const val DEBUGGER = "com.intellij/intellij.platform.debugger"

@Remote("com.intellij.xdebugger.XDebuggerManager", plugin = DEBUGGER)
interface XDebuggerManager {
  fun getCurrentSession(): XDebugSession?
  fun getDebugSessions(): Array<XDebugSession>
  fun getBreakpointManager(): XBreakpointManager
}

@Remote("com.intellij.xdebugger.breakpoints.XBreakpointManager", plugin = DEBUGGER)
interface XBreakpointManager {
  fun getAllBreakpoints(): Array<XBreakpoint>
}

@Remote("com.intellij.xdebugger.breakpoints.XBreakpoint", plugin = DEBUGGER)
interface XBreakpoint

@Remote("com.intellij.xdebugger.breakpoints.XLineBreakpoint", plugin = DEBUGGER)
interface XLineBreakpoint {
  fun getLine(): Int
  fun setCondition(condition: String?)
  fun setLogExpression(expression: String?)
  fun setSuspendPolicy(policy: SuspendPolicy)
}

@Remote("com.intellij.xdebugger.breakpoints.SuspendPolicy", plugin = DEBUGGER)
interface SuspendPolicy {
  fun valueOf(name: String): SuspendPolicy
}

@Remote("com.intellij.xdebugger.XDebugSession", plugin = DEBUGGER)
interface XDebugSession {
  fun isSuspended(): Boolean
  fun isStopped(): Boolean
  fun getSessionName(): String
  fun resume()
  fun areBreakpointsMuted(): Boolean
  fun getCurrentPosition(): XSourcePosition?
  fun getConsoleView(): SessionConsole?
}

@Remote("com.intellij.execution.ui.ConsoleView")
interface SessionConsole

@Remote("com.intellij.execution.impl.ConsoleViewImpl")
private interface ConsoleText {
  fun flushDeferredText()
  fun getText(): String
}

@Remote("com.intellij.xdebugger.XSourcePosition", plugin = DEBUGGER)
interface XSourcePosition {
  fun getFile(): VirtualFile
  fun getLine(): Int
}

fun Driver.debugSession(): XDebugSession? = service<XDebuggerManager>(singleProject()).getCurrentSession()

/** The number of the breakpoints that the debugger knows. The editor shows a new breakpoint a moment before. */
fun Driver.breakpointCount(): Int =
  withContext(OnDispatcher.EDT) { service<XDebuggerManager>(singleProject()).getBreakpointManager().getAllBreakpoints().size }

/** Adds a breakpoint on [line] (from 1). With [log], it writes the value of this expression and does not stop the program. */
fun Driver.addBreakpoint(file: String, line: Int, condition: String? = null, log: String? = null) {
  val count = breakpointCount()
  toggleLineBreakpoint(file, line - 1)
  waitFor("The breakpoint is there", 10.seconds) { breakpointCount() == count + 1 }
  withContext(OnDispatcher.EDT) {
    val breakpoint = service<XDebuggerManager>(singleProject()).getBreakpointManager().getAllBreakpoints().mapNotNull {
      runCatching { cast(it, XLineBreakpoint::class).takeIf { it.getLine() == line - 1 } }.getOrNull()
    }.single()
    if (condition != null) breakpoint.setCondition(condition)
    if (log != null) {
      breakpoint.setLogExpression(log)
      breakpoint.setSuspendPolicy(utility(SuspendPolicy::class).valueOf("NONE"))
    }
  }
}

fun Driver.debugSessions(): List<XDebugSession> = service<XDebuggerManager>(singleProject()).getDebugSessions().toList()

/** The place where the program stands, or null while it runs. */
fun Driver.suspendedAt(): Place? = withContext(OnDispatcher.EDT) {
  debugSession()?.takeIf { it.isSuspended() }?.getCurrentPosition()?.let { Place(it.getFile().getName(), it.getLine() + 1) }
}

/** The gutter of the open file. The consoles have a gutter too. */
private fun Driver.editorGutter() = ui.gutter("//div[@class='EditorTabs']//div[@class='EditorGutterComponentImpl']")

/** The lines (from 1) that have the run icon in the gutter of the selected editor. */
fun Driver.runIcons(): List<Int> = gutterIcons("run")

/** The lines with an icon of the gutter whose file name contains [name]. */
fun Driver.gutterIcons(name: String): List<Int> =
  // The highlighting can replace the icons while the test reads them.
  runCatching { editorGutter().icons.filter { name in it.fileName() }.map { it.line + 1 } }.getOrDefault(emptyList())

/** Clicks the run icon on [line] and the item of the menu that starts with [item], for example "Debug". */
fun Driver.clickRunIcon(line: Int, item: String) {
  // A notification or a new highlighting can close the menu before the test reads it. Then this opens it again.
  repeat(3) {
    clickGutterIcon(line, "run")
    if (runCatching { clickInPopup(item, 8.seconds) { it.startsWith(item) } }.isSuccess) return
  }
  clickGutterIcon(line, "run")
  clickInPopup(item) { it.startsWith(item) }
}

fun Driver.clickGutterIcon(line: Int, name: String) {
  val gutter = editorGutter()
  fun location() = runCatching { gutter.icons.firstOrNull { it.line + 1 == line && name in it.fileName() }?.location }.getOrNull()
  // A code lens above the line moves the icon down. A click at the old place would toggle a breakpoint.
  val place = waitFor("Line $line has the icon '$name' at one place", 2.minutes, getter = {
    location()?.also { Thread.sleep(700) }?.takeIf { it == location() }
  }, checker = { it != null })!!
  gutter.postClick(place)
}

@Remote("com.intellij.ide.ActivityTracker")
private interface RemoteActivityTracker {
  fun getInstance(): RemoteActivityTracker
  fun inc()
}

/** Makes the IDE update its toolbars. It does this only after an activity of the user, and a test has no mouse and no keys. */
private fun Driver.updateToolbars() = utility(RemoteActivityTracker::class).getInstance().inc()

/** Clicks the toolbar button [name] of the debugger. */
fun Driver.clickDebugButton(name: String) {
  // A button is off for a moment after each step of the program.
  val button = waitFor("The button '$name' is on", 30.seconds, interval = 500.milliseconds, getter = {
    updateToolbars()
    ui.xx("//div[(@class='ActionButton' or @class='MyActionButton') and starts-with(@accessiblename, '$name')]").list().firstOrNull { it.component.isEnabled() }
  }, checker = { it != null })!!
  button.postClick(button.component.let { java.awt.Point(it.width / 2, it.height / 2) })
}

/** Clicks the button "Do Refactor" of the rename preview. It is off until the search for the usages ends. */
fun Driver.applyRename() {
  val button = ui.x("//div[contains(@class, 'Button') and @visible_text='Do Refactor']")
  waitFor("The button 'Do Refactor' is on", 30.seconds) {
    updateToolbars()
    button.component.isEnabled()
  }
  button.clickMiddle()
}

fun Driver.waitForStop(place: Place) =
  waitFor("The program stops at $place", 3.minutes, getter = { suspendedAt() }, checker = { it == place })

@Remote("com.intellij.notification.ActionCenter")
private interface RemoteActionCenter {
  fun getNotifications(project: Project): List<RemoteNotification>
}

@Remote("com.intellij.notification.Notification")
private interface RemoteNotification {
  fun getContent(): String
}

/** The texts of the notifications. A balloon breaks its lines and goes away, so this reads the list of the IDE. */
fun Driver.notifications(): List<String> = utility(RemoteActionCenter::class).getNotifications(singleProject()).map { it.getContent() }

/** The text of the consoles. */
fun Driver.consoleText(): String =
  ui.xx("//div[@class='ConsoleViewImpl' or @class='DAPConsoleView' or contains(@class, 'ConsoleView')]//div[@class='EditorComponentImpl']", JEditorUiComponent::class.java)
    .list().joinToString("\n") { it.text }

/** The text of the console of the debug session, also when an other tab hides it. */
fun Driver.sessionText(session: XDebugSession? = debugSession()): String = withContext(OnDispatcher.EDT) {
  session?.getConsoleView()?.let { cast(it, ConsoleText::class) }?.run { flushDeferredText(); getText() }.orEmpty()
}

/** All names and values of the open variables, also the ones that the tree does not show now. */
fun Driver.openVariables(): String =
  ui.xx("//div[@class='XDebuggerTree']", JTreeUiComponent::class.java).list().joinToString(" ") { tree -> tree.collectExpandedPaths().joinToString(" ") { it.path.last() } }

/** Opens the groups of the variables, for example "Locals", and gives the variables and their values. */
fun Driver.variables(): String =
  ui.xx("//div[@class='XDebuggerTree']", JTreeUiComponent::class.java).list().joinToString(" ") { tree ->
    runCatching { tree.expandAll() }
    tree.getAllTexts().joinToString(" ") { it.text }
  }

/** Like [variables], but it opens only the first group. The prototypes of an object of JavaScript have no end. */
fun Driver.firstVariables(): String =
  ui.xx("//div[@class='XDebuggerTree']", JTreeUiComponent::class.java).list().joinToString(" ") { tree ->
    runCatching { tree.getAllTexts().firstOrNull { it.text in FIRST_GROUPS }?.let { tree.expandPath(it.text, fullMatch = true) } }
    tree.getAllTexts().joinToString(" ") { it.text }
  }

private val FIRST_GROUPS = setOf("Locals", "Module")

/** The file name of the icon. It is empty for an icon without a file. */
private fun GutterUiComponent.GutterIcon.fileName(): String = runCatching { getIconPath() }.getOrDefault("").substringAfterLast('/').lowercase()
