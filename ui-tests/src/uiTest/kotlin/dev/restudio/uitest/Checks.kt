package dev.restudio.uitest

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.client.utility
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.ui.ui
import dev.restudio.data.ui.ScreenReference
import dev.restudio.data.ui.UiTestIde
import java.nio.file.Files
import java.nio.file.Path

/**
 * Collects the failures of one IDE run. The start of an IDE and of a language server is slow, so one run has many checks.
 * A failed check does not stop the next one.
 */
class Checks(private val onFailure: (String) -> Unit) {
  private val failures = mutableListOf<Pair<String, Throwable>>()

  fun check(name: String, block: () -> Any?) {
    val start = System.currentTimeMillis()
    val failure = runCatching(block).exceptionOrNull()
    val time = System.currentTimeMillis() - start
    println(if (failure == null) "CHECK ok   $name ($time ms)" else "CHECK FAIL $name ($time ms): ${failure.message?.lines()?.take(3)?.joinToString(" ")}")
    if (failure != null) {
      failures += name to failure
      runCatching { onFailure(name.replace(Regex("[^A-Za-z0-9]+"), "-")) }.onFailure(failure::addSuppressed)
    }
  }

  /** A check of a function that the IDE gives only to its active window. A local run can be in the background. CI runs it always. */
  fun checkInActiveWindow(driver: Driver, name: String, block: () -> Any?) {
    if (System.getenv("CI") == null && !driver.hasActiveWindow()) println("CHECK skip $name: the IDE window is not active")
    else check(name, block)
  }

  fun finish() {
    if (failures.isEmpty()) return
    val error = AssertionError(failures.joinToString("\n", "${failures.size} checks failed:\n") { (name, failure) -> "- $name: ${failure.message}" })
    failures.forEach { error.addSuppressed(it.second) }
    throw error
  }
}

@Remote("java.awt.KeyboardFocusManager")
private interface RemoteFocusManager {
  fun getCurrentKeyboardFocusManager(): RemoteFocusManager
  fun getActiveWindow(): RemoteActiveWindow?
}

@Remote("java.awt.Window")
private interface RemoteActiveWindow

private fun Driver.hasActiveWindow(): Boolean =
  withContext(OnDispatcher.EDT) { utility(RemoteFocusManager::class).getCurrentKeyboardFocusManager().getActiveWindow() != null }

/** Runs [block] and fails at its end when one of its checks failed. Each failed check saves a picture of the windows. */
fun Driver.checks(run: String, block: Checks.() -> Unit) = Checks { name -> paintWindows("$run-$name") }.apply(block).finish()

/** Saves the picture of the IDE window, and of each popup and dialog. This does not need the screen recording permission of macOS. */
fun Driver.paintWindows(name: String) {
  val panes = listOf(ui.x("//div[@class='IdeFrameImpl']//div[@class='IdeRootPane']")) + ui.xx("//div[@class='HeavyWeightWindow']//div[@class='JRootPane']").list() +
              ui.xx("//div[@class='MyDialog']//div[@class='DialogRootPane']").list()
  panes.forEachIndexed { i, pane -> runCatching { ScreenReference.paint(pane, UiTestIde.screenshotDir.resolve("$name-$i.png")) } }
}

/** Writes the files of a project. The key is the path. */
fun Path.writeFiles(files: Map<String, String>): Path = apply {
  for ((path, text) in files) {
    val file = resolve(path)
    Files.createDirectories(file.parent)
    Files.writeString(file, text.trim() + "\n")
  }
}

fun <T> expect(expected: T, actual: T, what: String) {
  if (expected != actual) throw AssertionError("$what: expected <$expected>, but was <$actual>")
}

/** The text without the blanks. A component can paint one text in parts. */
fun String.compact(): String = filterNot { it.isWhitespace() }
