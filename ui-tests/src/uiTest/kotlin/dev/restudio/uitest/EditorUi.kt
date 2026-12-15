package dev.restudio.uitest

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.client.service
import com.intellij.driver.client.utility
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.DumbService
import com.intellij.driver.sdk.FileEditorManager
import com.intellij.driver.sdk.FoldRegion
import com.intellij.driver.sdk.PsiManager
import com.intellij.driver.sdk.findFile
import com.intellij.driver.sdk.getHighlights
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.openFile
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.ui.components.UiComponent
import com.intellij.driver.sdk.ui.components.common.JEditorUiComponent
import com.intellij.driver.sdk.ui.components.common.codeEditorForFile
import com.intellij.driver.sdk.ui.components.elements.JTableUiComponent
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import java.awt.Point
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The page objects and the steps that the editor tests share. */

val isMac: Boolean = "mac" in System.getProperty("os.name").lowercase()

/** Opens [path] and gives its editor. */
fun Driver.open(path: String): JEditorUiComponent {
  openFile(path, waitForCodeAnalysis = false)
  val editor = ui.codeEditorForFile(path.substringAfterLast('/'))
  waitFor("The editor of $path opens", 60.seconds) { editor.present() }
  return editor
}

/** The offset of [word] in [context]. The context makes the place unique. */
fun JEditorUiComponent.offsetOf(context: String, word: String = context): Int {
  val at = text.indexOf(context)
  check(at >= 0) { "'$context' is not in the editor" }
  return at + context.indexOf(word).also { check(it >= 0) { "'$word' is not in '$context'" } }
}

/** Moves the caret to [offset], shows it and gives the place of the middle of its character. */
fun JEditorUiComponent.pointAt(offset: Int): Point {
  moveCaretToOffset(offset)
  scrollToCaret()
  return interact {
    val start = offsetToXY(offset)
    val end = offsetToXY(offset + 1)
    Point(if (end.y == start.y) (start.x + end.x) / 2 else start.x + 2, start.y + getLineHeight() / 2)
  }
}

fun JEditorUiComponent.clickAt(offset: Int, times: Int = 1) = postClick(pointAt(offset), times)

/** Clicks with the link key, as the user does for "Go to Declaration or Usages". */
fun JEditorUiComponent.linkClickAt(offset: Int) {
  val modifier = if (isMac) InputEvent.META_DOWN_MASK else InputEvent.CTRL_DOWN_MASK
  postClick(pointAt(offset), modifiers = modifier)
}

/**
 * Moves the mouse with the link key from [from] to [to], then clicks there. The caret stays at its place until the click.
 * Each step asks the language server again, so the answer of an earlier step can come late.
 */
fun JEditorUiComponent.linkHoverAndClick(from: Int, to: Int) {
  val modifier = if (isMac) InputEvent.META_DOWN_MASK else InputEvent.CTRL_DOWN_MASK
  fun points() = interact { (from..to).map { offsetToXY(it).let { point -> Point(point.x + 2, point.y + getLineHeight() / 2) } } }
  // After the file opens, the "1 reference" lines come and move the code down. A click at the old place hits an other word.
  repeat(5) {
    val points = points()
    for (point in points) postClick(point, times = 0, modifiers = modifier)
    if (points() == points) {
      postClick(points.last(), modifiers = modifier)
      if (points() == points) return
      escape()
    }
  }
  error("The code in the editor does not stop moving")
}

/**
 * Posts the mouse events of a click to the event queue of the IDE, as the operating system does. The keys of the driver robot
 * work only while the IDE window has the focus, and a person can use the computer during the test.
 */
fun UiComponent.postClick(point: Point, times: Int = 1, modifiers: Int = 0) {
  // The click can remove the component or hide its tab. So this finds it one time.
  val target = component
  driver.withContext(OnDispatcher.EDT) {
    val queue = driver.utility(RemoteToolkit::class).getDefaultToolkit().getSystemEventQueue()
    fun post(id: Int, count: Int, pressed: Int, button: Int) = queue.postEvent(
      driver.new(RemoteMouseEvent::class, target, id, System.currentTimeMillis(), modifiers or pressed, point.x, point.y, count, false, button),
    )
    post(MouseEvent.MOUSE_MOVED, 0, 0, MouseEvent.NOBUTTON)
    for (count in 1..times) {
      post(MouseEvent.MOUSE_PRESSED, count, InputEvent.BUTTON1_DOWN_MASK, MouseEvent.BUTTON1)
      post(MouseEvent.MOUSE_RELEASED, count, 0, MouseEvent.BUTTON1)
      post(MouseEvent.MOUSE_CLICKED, count, 0, MouseEvent.BUTTON1)
    }
  }
  // An empty task runs after the events.
  driver.withContext(OnDispatcher.EDT) { target.isShowing() }
}

@Remote("java.awt.Toolkit")
interface RemoteToolkit {
  fun getDefaultToolkit(): RemoteToolkit
  fun getSystemEventQueue(): RemoteEventQueue
}

@Remote("java.awt.EventQueue")
interface RemoteEventQueue {
  fun postEvent(event: RemoteMouseEvent)
}

@Remote("java.awt.event.MouseEvent")
interface RemoteMouseEvent

/** Closes the popup or the list at the caret. */
fun JEditorUiComponent.escape() {
  driver.ui.xx("//div[@class='HeavyWeightWindow']").list().forEach { popup ->
    runCatching { driver.withContext(OnDispatcher.EDT) { driver.cast(popup.component, RemoteWindow::class).dispose() } }
  }
  runCatching { action("EditorEscape") }
}

@Remote("java.awt.Window")
interface RemoteWindow {
  fun dispose()
}

fun JEditorUiComponent.action(id: String) = driver.invokeAction(id, now = false, component = component)

/** The file of the selected editor, and the line of its caret. */
data class Place(val file: String, val line: Int)

fun Driver.currentPlace(): Place? = withContext(OnDispatcher.EDT) {
  service<FileEditorManager>(singleProject()).getSelectedTextEditor()?.let {
    Place(it.getVirtualFile().getName(), it.getCaretModel().getLogicalPosition().getLine() + 1)
  }
}

/**
 * Repeats "Go to Declaration" until it works. The language server installs itself and reads the project first.
 * Then it waits for the end of the indexing, because the IDE searches no usages before that.
 */
fun Driver.waitForServer(path: String, context: String, word: String, target: Place, timeout: Duration = 6.minutes) {
  waitFor("The language server goes from $word to $target", timeout, interval = 3.seconds) {
    val editor = open(path)
    editor.moveCaretToOffset(editor.offsetOf(context, word) + 1)
    editor.action("GotoDeclarationOnly")
    runCatching { waitFor("The place is $target", 4.seconds) { currentPlace() == target } }.isSuccess
  }
  waitFor("The indexing ends", 3.minutes) { !service<DumbService>(singleProject()).isDumb() }
}

/** The errors and warnings of the open file. */
fun Driver.problems(editor: JEditorUiComponent): List<String> =
  getHighlights(editor.document).filter { it.getSeverity().getName() in setOf("ERROR", "WARNING") }
    .map { "${it.getSeverity().getName()} '${it.getText()}': ${it.getDescription()}" }

@Remote("com.intellij.openapi.editor.CustomFoldRegion")
interface CustomFold {
  fun getWidthInPixels(): Int
}

/** The documentation comments that the editor shows rendered. A rendered comment is a custom fold region. */
fun JEditorUiComponent.renderedComments(): List<FoldRegion> =
  foldRegions.filter { region -> runCatching { driver.cast(region, CustomFold::class).getWidthInPixels() }.isSuccess }

/** The rows of the popup "Usages". It is empty without a popup. */
fun Driver.usagesInPopup(): List<String> =
  ui.xx("//div[@class='ShowUsagesTable']", JTableUiComponent::class.java).list().singleOrNull()
    ?.content()?.toSortedMap()?.values?.map { row -> row.values.joinToString(" ") }.orEmpty()

/** The text of each breadcrumb bar. The bar paints a name in parts, so this joins them. */
fun Driver.breadcrumbs(): List<String> =
  ui.xx("//div[contains(@class, 'Breadcrumbs')]").list().map { bar -> bar.getAllTexts().sortedBy { it.point.x }.joinToString("") { it.text } }

/** The rows of the completion list. A row paints its name in parts, so this joins the texts of a row without the blanks. */
fun Driver.lookupItems(): List<String> =
  ui.xx("//div[@class='LookupList']").list().flatMap { list ->
    list.getAllTexts().groupBy { it.point.y }.toSortedMap().values.map { row -> row.sortedBy { it.point.x }.joinToString("") { it.text }.compact() }
  }

/** The text of all popups. */
fun Driver.popupText(): String =
  ui.xx("//div[@class='HeavyWeightWindow']").list().joinToString(" ") { popup -> popup.getAllTexts().joinToString(" ") { it.text } }

/** Clicks the first item of a menu or a list in a popup that [matches]. */
fun Driver.clickInPopup(name: String, timeout: Duration = 20.seconds, matches: (String) -> Boolean) {
  waitFor("A popup has '$name'", timeout, interval = 500.milliseconds, errorMessage = { "The popups: ${popupText()}" }, getter = {
    // A popup can close while this reads it. Then the next round reads again.
    runCatching {
      val items = ui.xx("//div[@class='HeavyWeightWindow']//div[@class='MyList' or @class='ActionMenuItem' or @class='ActionMenu']").list()
      items.firstNotNullOfOrNull { item -> item.getAllTexts().firstOrNull { matches(it.text) }?.let { item to it.point } }
    }.getOrNull()
  }, checker = { it != null })!!.let { (item, point) -> item.postClick(point) }
}

/** The language of the PSI of [file]. It explains a missing icon. */
fun Driver.describe(file: String): String {
  val virtualFile = findFile(file) ?: return "no file"
  return withReadAction {
    val psi = service<PsiManager>(singleProject()).findFile(virtualFile)
    psi?.let { cast(it, RemotePsiFile::class) }?.let { "language ${it.getLanguage().getID()}, ${it.getViewProvider()}" } ?: "no PSI"
  }
}

@Remote("com.intellij.psi.PsiFile")
interface RemotePsiFile {
  fun getLanguage(): RemoteLanguage
  fun getViewProvider(): RemoteViewProvider
}

@Remote("com.intellij.lang.Language")
interface RemoteLanguage {
  fun getID(): String
}

@Remote("com.intellij.psi.FileViewProvider")
interface RemoteViewProvider
