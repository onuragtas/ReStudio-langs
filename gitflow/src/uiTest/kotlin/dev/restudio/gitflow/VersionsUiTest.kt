package dev.restudio.gitflow

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.client.service
import com.intellij.driver.model.OnDispatcher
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
import org.junit.jupiter.api.Assertions.assertTrue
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

  private fun git(vararg args: String): String = command(project, "git", "-c", "user.name=Ada", "-c", "user.email=ada@example.com", *args)

  private fun command(folder: Path, vararg args: String): String {
    val process = ProcessBuilder(*args).directory(folder.toFile()).redirectErrorStream(true).start()
    val output = process.inputStream.readAllBytes().decodeToString()
    check(process.waitFor() == 0) { "${args.joinToString(" ")}: $output" }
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

  /** Runs [action] until its dialog [title] opens. The action is off while the last Git Flow operation runs. */
  private fun Driver.openDialog(action: String, title: String): DialogUiComponent {
    val dialog = ui.x("//div[@title='$title']", DialogUiComponent::class.java)
    waitFor("The dialog '$title' opens", 60.seconds, interval = 1.seconds) {
      dialog.present() || run {
        runCatching { run(action) }
        runCatching { waitFor("dialog", 5.seconds) { dialog.present() } }.isSuccess
      }
    }
    return dialog
  }

  private val Driver.versions: JTableUiComponent get() = ui.x("//div[@class='VersionsPanel']//div[@class='JBTable']", JTableUiComponent::class.java)
  private fun Driver.titles(): List<String> = versions.content().toSortedMap().values.map { it.getValue(0) }
  private fun Driver.states(): List<String> = versions.content().toSortedMap().values.map { it.getValue(4) }

  private val Driver.conflicts: DialogUiComponent get() = ui.x("//div[@class='MyDialog' and @title='Conflicts']", DialogUiComponent::class.java)

  /** Takes the side of the undo: the second "Accept" of the row. */
  private fun Driver.acceptTheirs() {
    waitFor("The merge dialog opens", 90.seconds) { conflicts.present() }
    val table = conflicts.x("//div[@class='MergeConflictsTreeTable']")
    waitFor("The row has its buttons", 15.seconds) { table.getAllTexts { it.text == "Accept" }.size == 2 }
    table.getAllTexts { it.text == "Accept" }.maxBy { it.point.x }.click()
    if (conflicts.present()) conflicts.pressButton("Accept and Finish")
  }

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

      openDialog("FinishHotfix", "Finish Hotfix").apply {
        shows("No conflicts.")
        x("//div[@class='JBCheckBox' and contains(@visible_text, 'Push')]").click()
        paintAndPress("finish", "Finish")
      }
      waitFor("The server has the version", 60.seconds) { "refs/tags/v1.0.4" in git("ls-remote", "origin") && !hasBranch("hotfix/v1.0.4") }
      waitFor("The table has the new version", 60.seconds) { versions.rowCount() == 5 }
      assertEquals(listOf("Last version", "In v1.0.4", "Undone", "", ""), states())
      ui.x("//div[@class='VersionsPanel']").paint("versions-undone")

      // The task number finds the version, and the return to a version asks about the work without one.
      openDialog("UndoTasks", "Undo Tasks").apply {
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
      openDialog("StartHotfix", "Start Hotfix").apply {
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

  /** A feature goes to the test server, then alone into a hotfix, and the test branch gets the release. */
  @Test
  fun worksOnAFeature() {
    prepare()
    git("push", "origin", "main:refs/heads/test")
    UiTestIde.run("worksOnAFeature", project) {
      openVersions()
      fun onServer(path: String, branch: String) = git("fetch", "origin").let { runCatching { git("show", "origin/$branch:$path") }.getOrNull() }

      openDialog("StartFeature", "Start Feature").apply {
        x("//div[@class='JBTextField']").enterText("SHOP-20")
        paintAndPress("feature-start", "Start")
      }
      waitFor("The feature is open", 60.seconds) { git("branch", "--show-current") == "feature/SHOP-20" }
      assertEquals(git("rev-parse", "dev"), git("rev-parse", "HEAD"))
      commit("src/coupon.txt", "coupon\n", "SHOP-20 add the coupon")

      openDialog("SendToEnvironment", "Send to Test Branch").apply {
        shows("No conflicts.")
        shows("SHOP-20 add the coupon")
        paintAndPress("feature-send", "Send")
      }
      waitFor("The test branch on the server has the feature", 60.seconds) { onServer("src/coupon.txt", "test") == "coupon" }
      assertEquals("feature/SHOP-20", git("branch", "--show-current"))
      assertEquals(null, onServer("src/coupon.txt", "main"))

      openDialog("TakeIntoHotfix", "Take into Hotfix").apply {
        shows("No conflicts.")
        paintAndPress("feature-take", "Take")
      }
      waitFor("The hotfix has the feature", 60.seconds) { git("branch", "--show-current") == "hotfix/v1.0.4" && file("src/coupon.txt") == "coupon\n" }

      openDialog("FinishHotfix", "Finish Hotfix").apply {
        shows("No conflicts.")
        x("//div[@class='JBCheckBox' and contains(@visible_text, 'Push')]").click()
        pressButton("Finish")
      }
      waitFor("The server has the version", 60.seconds) { onServer("src/coupon.txt", "main") == "coupon" && !hasBranch("hotfix/v1.0.4") }

      openDialog("UpdateEnvironments", "Update Test Branches").apply {
        shows("No conflicts.")
        paintAndPress("feature-update", "Update")
      }
      waitFor("The test branch has the release", 60.seconds) { git("fetch", "origin").let { runCatching { git("merge-base", "--is-ancestor", "main", "origin/test") }.isSuccess } }

      // A folder has no web page, so the remote gets the address of a server. The dialog does not connect to it.
      val remote = git("remote", "get-url", "origin")
      git("remote", "set-url", "origin", "https://github.com/example/shop.git")
      openDialog("CreateMergeRequest", "Create Merge Request").apply { paintAndPress("feature-request", "Cancel") }
      git("remote", "set-url", "origin", remote)
      openDialog("StartRelease", "Start Release").apply { paintAndPress("release-start", "Start") }
      waitFor("The release is open", 60.seconds) { git("branch", "--show-current").startsWith("release/") }
    }
  }

  /** The menu of the status bar, from the start of the project. */
  @Test
  fun usesTheStatusBar() {
    prepare()
    UiTestIde.run("usesTheStatusBar", project) {
      waitForProjectOpen(3.minutes)
      fun widget(text: String) = ui.x("//div[contains(@class, 'StatusBar')]//div[@visible_text='$text']")

      /** Clicks [item] in the open popup. */
      fun select(item: String, name: String) {
        val popup = ui.x("//div[contains(@class, 'HeavyWeightWindow')]")
        waitFor("The popup has: $item", 60.seconds) { popup.present() && popup.getAllTexts { it.text.startsWith(item) }.isNotEmpty() }
        popup.xx("//div[contains(@class, 'JRootPane') or contains(@class, 'JLayeredPane')]").list().first().paint(name)
        // A popup that just opened can ignore a click on a slow computer. The selected item closes the popup.
        waitFor("The popup closes after a click on: $item", 30.seconds, interval = 2.seconds) {
          val texts = if (popup.present()) runCatching { popup.getAllTexts { it.text.startsWith(item) } }.getOrDefault(emptyList()) else emptyList()
          if (texts.isNotEmpty()) runCatching { texts.first().click() }
          texts.isEmpty()
        }
      }

      fun openMenu(text: String, item: String) {
        waitFor("The status bar shows: $text", 2.minutes) { widget(text).present() }
        // While the project opens, the status bar moves its widgets, and a click can miss.
        waitFor("The menu opens", 60.seconds, interval = 1.seconds) {
          widget(text).click()
          runCatching { waitFor("popup", 5.seconds) { ui.x("//div[contains(@class, 'HeavyWeightWindow')]").present() } }.isSuccess
        }
        select(item, "status-menu")
      }

      openMenu("Git Flow", "Show Versions")
      waitFor("The Versions tab opens", 60.seconds) { ui.xx("//div[@class='VersionsPanel']").list().isNotEmpty() }

      openMenu("Git Flow", "Go Back to Version…")
      select("v1.0.2", "status-versions")
      ui.dialog(title = "Go Back to v1.0.2") {
        shows("No conflicts.")
        pressButton("Cancel")
      }

      openMenu("Git Flow", "Redo Version…")
      ui.dialog(title = "Git Flow") {
        shows("There is no undone version.")
        pressButton("OK")
      }

      openMenu("Git Flow", "Undo Version…")
      select("v1.0.3", "status-undo")
      ui.dialog(title = "Undo Changes") {
        shows("No conflicts. Changed files: 1.")
        pressButton("Start")
      }
      waitFor("The hotfix has the undo", 60.seconds) { hasBranch("hotfix/v1.0.4") && file("src/pay.txt") == null }

      openMenu("Git Flow: v1.0.4", "Finish Hotfix…")
      ui.dialog(title = "Finish Hotfix") {
        shows("No conflicts.")
        pressButton("Finish")
      }
      waitFor("The hotfix is finished", 60.seconds) { !hasBranch("hotfix/v1.0.4") }
      openMenu("Git Flow", "Redo Version…")
      select("v1.0.3", "status-redo")
      ui.dialog(title = "Redo Changes") {
        shows("v1.0.5")
        pressButton("Cancel")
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
      waitFor("The merge dialog opens", 60.seconds) { conflicts.present() }
      conflicts.x("//div[@class='DialogRootPane']").paint("conflict")
      conflicts.closeDialog()
      waitFor("The stop removes the hotfix", 60.seconds) { !hasBranch("hotfix/v1.0.4") && git("status", "--porcelain", "--untracked-files=no").isEmpty() }
      assertEquals("dev", git("branch", "--show-current"))

      startUndo()
      acceptTheirs()
      waitFor("The hotfix is ready", 60.seconds) { runCatching { git("log", "-1", "--format=%s", "hotfix/v1.0.4") }.getOrNull() == "Undo v1.0.3" }
      assertEquals("README.txt\nsrc/cart.txt\nsrc/search.txt", git("ls-tree", "-r", "--name-only", "hotfix/v1.0.4"))
      assertEquals("", git("status", "--porcelain", "--untracked-files=no"))
    }
  }

  /**
   * The life of a project: hotfixes and the merge requests of a colleague, then undo, redo, undo by task, the return to a
   * version and an undo with a conflict. Each step goes to the server. Run it against an empty GitHub repository with
   * -Prestudio.gitflow.remote=https://github.com/NAME/REPOSITORY.git. The merge requests are real then.
   */
  @Test
  fun goesBackAndForward() {
    val gitHub = System.getProperty("restudio.gitflow.remote").orEmpty()
    val remote = gitHub.ifEmpty { UiTestIde.newProject("gitflow-remote").resolve("shop.git").toString() }
    if (gitHub.isEmpty()) command(UiTestIde.outDir, "git", "init", "--bare", "-b", "main", remote)
    project = UiTestIde.newProject("gitflow")
    git("init", "-b", "main")
    git("config", "user.name", "Ada")
    git("config", "user.email", "ada@example.com")
    git("remote", "add", "origin", remote)
    commit("README.txt", "Shop\n", "Start the shop")
    git("tag", "-a", "v1.0.1", "-m", "v1.0.1")
    git("branch", "dev")
    git("push", "origin", "main", "dev", "v1.0.1")
    git("checkout", "dev")
    val colleague = UiTestIde.newProject("gitflow-colleague").resolve("shop")
    command(UiTestIde.outDir, "git", "clone", remote, colleague.toString())
    command(colleague, "git", "config", "user.name", "Grace")
    command(colleague, "git", "config", "user.email", "grace@example.com")

    /** The colleague delivers without a version. */
    fun mergeRequest(task: String, path: String, text: String, title: String) {
      val branch = "feature/$task"
      command(colleague, "git", "fetch", "origin")
      command(colleague, "git", "checkout", "-B", branch, "origin/main")
      colleague.resolve(path).apply { parent.createDirectories() }.writeText(text)
      command(colleague, "git", "add", path)
      command(colleague, "git", "commit", "-m", "$task $title")
      if (gitHub.isEmpty()) {
        command(colleague, "git", "checkout", "-B", "main", "origin/main")
        command(colleague, "git", "merge", "--no-ff", "-m", "Merge branch '$branch' into 'main'", branch)
        command(colleague, "git", "push", "origin", "main")
      }
      else {
        command(colleague, "git", "push", "origin", branch)
        command(colleague, "gh", "pr", "create", "--base", "main", "--head", branch, "--title", "$task $title", "--body", "A change without a version.")
        command(colleague, "gh", "pr", "merge", branch, "--merge")
      }
    }

    fun onServer(): String {
      git("fetch", "origin")
      return git("ls-tree", "-r", "--name-only", "origin/main").lines().joinToString(" ") { it.removePrefix("src/") }
    }

    UiTestIde.run("goesBackAndForward", project) {
      openVersions()
      // The test IDE has no GitHub account, so Git asks the credential helper of the computer.
      if (gitHub.isNotEmpty()) service<GitSettings>().setUseCredentialHelper(true)

      fun refresh(title: String) {
        ui.x("//div[@class='VersionsPanel']//div[@accessiblename='Refresh']").click()
        waitFor("The table has: $title", 90.seconds) { titles().any { title in it } }
      }

      fun start(version: String, task: String) {
        openDialog("StartHotfix", "Start Hotfix").apply {
          shows(version)
          xx("//div[@class='JBTextField']").list()[1].enterText(task)
          paintAndPress("life-start", "Start")
        }
        waitFor("The hotfix is open", 90.seconds) { git("branch", "--show-current") == "hotfix/$version" }
      }

      fun finish(version: String) {
        openDialog("FinishHotfix", "Finish Hotfix").apply {
          shows("Commits: ")
          x("//div[@class='JBCheckBox' and contains(@visible_text, 'Push')]").click()
          paintAndPress("life-finish-$version", "Finish")
        }
        waitFor("The server has $version", 120.seconds) { "refs/tags/$version" in git("ls-remote", "origin") && !hasBranch("hotfix/$version") }
        waitFor("The table has $version", 60.seconds) { titles().any { it.startsWith(version) } }
      }

      /** The row of a version, or of the merge request of a task. */
      fun row(name: String) = titles().indexOfFirst { it == name || it.startsWith("$name ") || (it.startsWith("Merge ") || it.startsWith("SHOP-")) && name in it }.also { check(it >= 0) { name } }

      fun change(names: String, menu: String, dialog: String, new: String, confirm: Boolean = false, isConflict: Boolean = false) {
        val rows = names.split(' ').map(::row)
        withContext(OnDispatcher.EDT) {
          val table = cast(versions.component, SwingTable::class)
          table.clearSelection()
          for (row in rows) table.addRowSelectionInterval(row, row)
        }
        versions.rightClickCell(rows.last(), 0)
        ui.popupMenu().select(menu)
        ui.dialog(title = dialog) {
          shows(new)
          shows(if (isConflict) "The merge dialog opens" else "No conflicts.")
          if (confirm) x("//div[@class='JBCheckBox' and contains(@visible_text, 'Also take away')]").click()
          paintAndPress("life-$new", "Start")
        }
      }

      fun waitForCommit(version: String, subject: String) = waitFor("$version has: $subject", 90.seconds) {
        runCatching { git("log", "-1", "--format=%s", "hotfix/$version") }.getOrNull() == subject
      }

      start("v1.0.2", "SHOP-101")
      commit("src/cart.txt", "cart\n", "SHOP-101 add the cart")
      finish("v1.0.2")
      mergeRequest("SHOP-102", "src/search.txt", "search\n", "Add the search")
      start("v1.0.3", "SHOP-103")
      commit("src/pay.txt", "card\n", "SHOP-103 add the payment")
      finish("v1.0.3")
      mergeRequest("SHOP-104", "src/invoice.txt", "invoice\n", "Add the invoice")
      refresh("SHOP-104")
      assertEquals("README.txt cart.txt invoice.txt pay.txt search.txt", onServer())

      change("v1.0.3", "Undo…", "Undo Changes", "v1.0.4")
      waitForCommit("v1.0.4", "Undo v1.0.3")
      finish("v1.0.4")
      assertEquals("README.txt cart.txt invoice.txt search.txt", onServer())

      change("v1.0.3", "Redo…", "Redo Changes", "v1.0.5")
      waitForCommit("v1.0.5", "Redo v1.0.3")
      finish("v1.0.5")
      assertEquals("README.txt cart.txt invoice.txt pay.txt search.txt", onServer())

      openDialog("UndoTasks", "Undo Tasks").apply {
        x("//div[contains(@class, 'TextField')]").enterText("SHOP-101")
        pressButton("OK")
      }
      ui.dialog(title = "Undo SHOP-101") {
        shows("v1.0.6")
        shows("No conflicts.")
        paintAndPress("life-v1.0.6", "Start")
      }
      waitForCommit("v1.0.6", "Undo v1.0.2")
      finish("v1.0.6")
      assertEquals("README.txt invoice.txt pay.txt search.txt", onServer())

      mergeRequest("SHOP-105", "src/help.txt", "help\n", "Add the help")
      refresh("SHOP-105")
      change("v1.0.5", "Go Back to This Version…", "Go Back to v1.0.5", "v1.0.7", confirm = true)
      waitForCommit("v1.0.7", "Go back to v1.0.5")
      finish("v1.0.7")
      assertEquals("README.txt cart.txt invoice.txt pay.txt search.txt", onServer())
      assertEquals(git("rev-parse", "v1.0.5^{tree}"), git("rev-parse", "v1.0.7^{tree}"))

      mergeRequest("SHOP-106", "src/pay.txt", "card and bank\n", "Add the bank payment")
      refresh("SHOP-106")
      change("v1.0.3", "Undo…", "Undo Changes", "v1.0.8", isConflict = true)
      acceptTheirs()
      waitForCommit("v1.0.8", "Undo v1.0.3")
      finish("v1.0.8")
      assertEquals("README.txt cart.txt invoice.txt search.txt", onServer())

      // A version and a merge request in one step, and then the undo of this undo.
      change("v1.0.2 SHOP-104", "Undo…", "Undo Changes", "v1.0.9")
      waitForCommit("v1.0.9", "Undo v1.0.2")
      finish("v1.0.9")
      assertEquals("README.txt search.txt", onServer())
      change("v1.0.9", "Undo…", "Undo Changes", "v1.0.10")
      waitForCommit("v1.0.10", "Undo v1.0.9")
      finish("v1.0.10")
      assertEquals("README.txt cart.txt invoice.txt search.txt", onServer())

      // An undo and new work in one version. A colleague delivers while the hotfix is open.
      change("SHOP-102", "Undo…", "Undo Changes", "v1.0.11")
      waitFor("v1.0.11 has the undo", 90.seconds) { hasBranch("hotfix/v1.0.11") && file("src/search.txt") == null }
      commit("src/filter.txt", "filter\n", "SHOP-107 add a filter in place of the search")
      mergeRequest("SHOP-108", "src/stock.txt", "stock\n", "Add the stock")
      finish("v1.0.11")
      assertEquals("README.txt cart.txt filter.txt invoice.txt stock.txt", onServer())

      // The undo of the mixed version takes the filter away and brings the search back. The stock stays.
      change("v1.0.11", "Undo…", "Undo Changes", "v1.0.12")
      waitForCommit("v1.0.12", "Undo v1.0.11")
      finish("v1.0.12")
      assertEquals("README.txt cart.txt invoice.txt search.txt stock.txt", onServer())

      // An old undone version and a new one come back together.
      change("v1.0.11 v1.0.3", "Redo…", "Redo Changes", "v1.0.13")
      waitForCommit("v1.0.13", "Redo v1.0.11")
      finish("v1.0.13")
      assertEquals("README.txt cart.txt filter.txt invoice.txt pay.txt stock.txt", onServer())

      // The return to a version in the middle of all the undos.
      change("v1.0.9", "Go Back to This Version…", "Go Back to v1.0.9", "v1.0.14", confirm = true)
      waitForCommit("v1.0.14", "Go back to v1.0.9")
      finish("v1.0.14")
      assertEquals("README.txt search.txt", onServer())
      assertEquals(git("rev-parse", "v1.0.9^{tree}"), git("rev-parse", "v1.0.14^{tree}"))
      assertEquals(git("rev-parse", "origin/main^{tree}"), git("rev-parse", "origin/dev^{tree}"))
      val undone = states().zip(titles()).filter { it.first == "Undone" }.map { it.second.substringBefore(' ') }
      assertTrue(undone.containsAll(listOf("v1.0.2", "v1.0.3", "v1.0.10", "v1.0.13"))) { undone.toString() }
      assertEquals("", states()[row("v1.0.9")])
      ui.x("//div[@class='VersionsPanel']").paint("life-versions")
    }
    println("The repository of the test: $project")
  }
}

@Remote("javax.swing.JTable")
interface SwingTable {
  fun clearSelection()
  fun addRowSelectionInterval(first: Int, last: Int)
}

@Remote("git4idea.config.GitVcsApplicationSettings", plugin = "Git4Idea/intellij.vcs.git.backend")
interface GitSettings {
  fun setUseCredentialHelper(value: Boolean)
}
