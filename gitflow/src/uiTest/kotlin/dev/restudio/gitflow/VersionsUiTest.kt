package dev.restudio.gitflow

import com.intellij.driver.client.Driver
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.ui.components.UiComponent
import com.intellij.driver.sdk.ui.components.common.ideFrame
import com.intellij.driver.sdk.ui.components.elements.DialogUiComponent
import com.intellij.driver.sdk.ui.components.elements.JTableUiComponent
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.components.elements.popupMenu
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.waitForProjectOpen
import dev.restudio.data.ui.ScreenReference
import dev.restudio.data.ui.UiTestIde
import dev.restudio.data.ui.enterText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Undoes a version, finishes the hotfix and undoes a task, in a repository with the work of a colleague. */
class VersionsUiTest {
  private lateinit var project: Path

  private fun git(vararg args: String): String {
    val process = ProcessBuilder(listOf("git", "-c", "user.name=Ada", "-c", "user.email=ada@example.com") + args)
      .directory(project.toFile()).redirectErrorStream(true).start()
    val output = process.inputStream.readAllBytes().decodeToString()
    check(process.waitFor() == 0) { "git ${args.joinToString(" ")}: $output" }
    return output.trim()
  }

  private fun commit(path: String, text: String, message: String) {
    project.resolve(path).apply { parent.createDirectories() }.writeText(text)
    git("add", path)
    git("commit", "-m", message)
  }

  private fun merge(branch: String, message: String, tag: String?) {
    git("checkout", "main")
    git("merge", "--no-ff", "-m", message, branch)
    if (tag != null) {
      git("tag", "-a", tag, "-m", tag)
      git("checkout", "dev")
      git("merge", "--no-ff", "-m", "Merge tag '$tag' into dev", tag)
    }
  }

  private fun prepare() {
    project = UiTestIde.newProject("gitflow")
    git("init", "-b", "main")
    git("config", "user.name", "Ada")
    git("config", "user.email", "ada@example.com")
    val remote = UiTestIde.newProject("gitflow-remote")
    check(ProcessBuilder("git", "init", "--bare", "-b", "main", remote.resolve("shop.git").toString()).start().waitFor() == 0)
    git("remote", "add", "origin", remote.resolve("shop.git").toString())
    commit("README.txt", "Shop\n", "Start")
    git("tag", "-a", "v1.0.1", "-m", "v1.0.1")
    git("branch", "dev")
    git("checkout", "-b", "hotfix/v1.0.2", "main")
    commit("src/cart.txt", "cart\n", "SHOP-7 add the cart")
    merge("hotfix/v1.0.2", "Merge branch 'hotfix/v1.0.2'", "v1.0.2")
    git("checkout", "-b", "hotfix/v1.0.3", "main")
    commit("src/pay.txt", "broken\n", "SHOP-8 change the payment")
    merge("hotfix/v1.0.3", "Merge branch 'hotfix/v1.0.3'", "v1.0.3")
    git("checkout", "-b", "feature/SHOP-9", "main")
    commit("src/search.txt", "search\n", "Add the search")
    merge("feature/SHOP-9", "Merge branch 'feature/SHOP-9' into 'main'", null)
    git("branch", "-D", "hotfix/v1.0.2", "hotfix/v1.0.3", "feature/SHOP-9")
    git("push", "origin", "--all")
    git("push", "origin", "--tags")
    git("checkout", "dev")
  }

  private fun file(path: String): String? = project.resolve(path).takeIf { it.exists() }?.readText()
  private fun hasBranch(name: String) = runCatching { git("rev-parse", "--verify", "refs/heads/$name") }.isSuccess

  private fun UiComponent.paint(name: String) = ScreenReference.paint(this, UiTestIde.screenshotDir.resolve("$name.png"))
  private fun DialogUiComponent.shows(text: String) = waitFor("The dialog shows: $text", 60.seconds) { xx("//div[contains(@visible_text, '$text')]").list().isNotEmpty() }
  private fun DialogUiComponent.paintAndPress(name: String, button: String) {
    x("//div[@class='DialogRootPane']").paint(name)
    pressButton(button)
  }

  /** The IDE window can be in the background, so the action gets its context from the frame and not from the focus. */
  private fun Driver.run(action: String) = invokeAction("ReStudio.Gitflow.$action", now = false, component = ideFrame().component)

  private val Driver.versions: JTableUiComponent get() = ui.x("//div[@class='VersionsPanel']//div[@class='JBTable']", JTableUiComponent::class.java)
  private fun Driver.titles(): List<String> = versions.content().toSortedMap().values.map { it.getValue(0) }
  private fun Driver.states(): List<String> = versions.content().toSortedMap().values.map { it.getValue(4) }

  private fun Driver.openVersions() {
    waitForProjectOpen(3.minutes)
    waitFor("The Versions tab opens", 2.minutes, interval = 2.seconds) {
      // The action is off until the IDE knows the repository.
      runCatching { run("ShowVersions") }
      ui.xx("//div[@class='VersionsPanel']").list().isNotEmpty()
    }
  }

  @Test
  fun undoesAVersionAndATask() {
    prepare()
    UiTestIde.run("undoesAVersionAndATask", project) {
      openVersions()
      waitFor("The table has the versions", 60.seconds) { versions.rowCount() == 4 }
      ui.x("//div[@class='VersionsPanel']").paint("versions")
      assertEquals(listOf("Not in a version", "Last version", "", ""), states())

      versions.rightClickCell(1, 0)
      ui.popupMenu().select("Undo…")
      ui.dialog(title = "Undo Changes") {
        shows("No conflicts. Changed files: 1.")
        paintAndPress("undo", "Start")
      }
      waitFor("The hotfix has the undo", 60.seconds) { hasBranch("hotfix/v1.0.4") && file("src/pay.txt") == null }
      assertEquals("search\n", file("src/search.txt"))
      assertEquals("Undo v1.0.3", git("log", "-1", "--format=%s", "hotfix/v1.0.4"))

      run("FinishHotfix")
      ui.dialog(title = "Finish Hotfix") {
        shows("No conflicts.")
        x("//div[@class='JBCheckBox' and contains(@visible_text, 'Push')]").click()
        paintAndPress("finish", "Finish")
      }
      waitFor("The server has the version", 60.seconds) { "refs/tags/v1.0.4" in git("ls-remote", "origin") && !hasBranch("hotfix/v1.0.4") }
      waitFor("The table has the new version", 60.seconds) { versions.rowCount() == 5 }
      assertEquals(listOf("Last version", "In v1.0.4", "Undone", "", ""), states())
      ui.x("//div[@class='VersionsPanel']").paint("versions-undone")

      // The task number finds the version, and the return to a version asks about the work without one.
      run("UndoTasks")
      ui.dialog(title = "Undo Tasks") {
        x("//div[contains(@class, 'TextField')]").enterText("SHOP-7")
        pressButton("OK")
      }
      ui.dialog(title = "Undo SHOP-7") {
        shows("No conflicts. Changed files: 1.")
        paintAndPress("undo-task", "Cancel")
      }
      // A colleague released v1.0.5. Only the server has the tag, so the dialog must fetch it.
      val release = git("commit-tree", "main^{tree}", "-p", "main", "-m", "Release")
      git("push", "origin", "$release:refs/heads/main", "$release:refs/tags/v1.0.5")
      git("update-ref", "refs/remotes/origin/main", "main")
      run("StartHotfix")
      ui.dialog(title = "Start Hotfix") {
        shows("v1.0.6")
        paintAndPress("start", "Cancel")
      }
      versions.rightClickCell(titles().indexOfFirst { it.startsWith("v1.0.2") }, 0)
      ui.popupMenu().select("Go Back to This Version…")
      ui.dialog(title = "Go Back to v1.0.2") {
        shows("No conflicts. Changed files: 1.")
        shows("Also take away the changes that are not a version (1)")
        paintAndPress("go-back", "Cancel")
      }
    }
  }

  /** The colleague changed the same line after the version, so the undo has a conflict. */
  @Test
  fun solvesAConflict() {
    prepare()
    git("checkout", "main")
    commit("src/pay.txt", "broken and changed\n", "SHOP-10 change the payment again")
    git("push", "origin", "main")
    git("checkout", "dev")
    UiTestIde.run("solvesAConflict", project) {
      openVersions()
      waitFor("The table has the versions", 60.seconds) { versions.rowCount() == 5 }

      fun startUndo() {
        versions.rightClickCell(titles().indexOfFirst { it.startsWith("v1.0.3") }, 0)
        ui.popupMenu().select("Undo…")
        ui.dialog(title = "Undo Changes") {
          shows("src/pay.txt")
          paintAndPress("undo-conflict", "Start")
        }
      }

      startUndo()
      val conflicts = ui.x("//div[@class='MyDialog' and @title='Conflicts']", DialogUiComponent::class.java)
      waitFor("The merge dialog opens", 60.seconds) { conflicts.present() }
      conflicts.x("//div[@class='DialogRootPane']").paint("conflict")
      conflicts.closeDialog()
      waitFor("The stop removes the hotfix", 60.seconds) { !hasBranch("hotfix/v1.0.4") && git("status", "--porcelain", "--untracked-files=no").isEmpty() }
      assertEquals("dev", git("branch", "--show-current"))

      startUndo()
      waitFor("The merge dialog opens again", 60.seconds) { conflicts.present() }
      // The second "Accept" of the row takes the side of the undo.
      val accept = "//div[@class='MergeConflictsTreeTable']"
      waitFor("The row has its buttons", 15.seconds) { conflicts.x(accept).getAllTexts { it.text == "Accept" }.size == 2 }
      conflicts.x(accept).getAllTexts { it.text == "Accept" }.maxBy { it.point.x }.click()
      conflicts.x("//div[@class='DialogRootPane']").paint("conflict-solved")
      if (conflicts.present()) conflicts.pressButton("Accept and Finish")
      waitFor("The hotfix is ready", 60.seconds) { runCatching { git("log", "-1", "--format=%s", "hotfix/v1.0.4") }.getOrNull() == "Undo v1.0.3" }
      assertEquals("README.txt\nsrc/cart.txt\nsrc/search.txt", git("ls-tree", "-r", "--name-only", "hotfix/v1.0.4"))
      assertEquals("", git("status", "--porcelain", "--untracked-files=no"))
    }
  }
}
