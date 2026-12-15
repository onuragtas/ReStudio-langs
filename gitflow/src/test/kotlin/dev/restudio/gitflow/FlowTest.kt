package dev.restudio.gitflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/** The operations against real repositories in a temporary folder. */
class FlowTest {
  @get:Rule
  val temp = TemporaryFolder()

  private fun repository(develop: Boolean = true) = TestRepository(temp.newFolder().toPath(), develop)

  private fun TestRepository.apply(version: String, vararg steps: PlanStep, resolver: ConflictResolver = TestRepository.NEVER): Boolean =
    HotfixStart(git, config).start(version, "", false, ChangePlan(git, steps.toList()), resolver)

  private fun TestRepository.finish(branch: String, push: Boolean = true) = HotfixFinish(git, config, branch).finish(push, TestRepository.NEVER)
  private fun TestRepository.entry(title: String) = history.entries.first { it.title == title }

  @Test
  fun `the next version is after the tags and the started hotfixes`() {
    assertEquals("v1.0.519", VersionNumber.next(listOf("v1.0.518", "v1.0.99", "v1.0.600-beta.1"), listOf("v0.9.700")))
    assertEquals("v1.0.521", VersionNumber.next(listOf("v1.0.518"), listOf("v1.0.520")))
    assertEquals("2.4.10", VersionNumber.next(listOf("2.4.9"), emptyList()))
    assertNull(VersionNumber.next(listOf("latest", "20260101"), emptyList()))
  }

  @Test
  fun `a task number is not a word such as UTF-8`() {
    assertEquals(setOf("SHOP-12", "PAY2-3"), Tasks.find("SHOP-12: use UTF-8 and SHA-256, see PAY2-3 and x-SHOP-9"))
  }

  @Test
  fun `a merge request has its title and its branch`() {
    fun title(subject: String, body: String) = FlowCommit("a", listOf("b", "c"), "Ada", Instant.EPOCH, subject, body).title
    val gitHub = "Merge pull request #12 from ada/feature/SHOP-9"
    assertEquals("Add the search", title(gitHub, "Add the search"))
    assertEquals(gitHub, title(gitHub, ""))
    assertEquals("feature/SHOP-9", History.mergedBranch(gitHub))
    val gitLab = "Merge branch 'feature/SHOP-9' into 'main'"
    assertEquals("Add the search", title(gitLab, "Add the search\n\nSee merge request shop/shop!12"))
    assertEquals(gitLab, title(gitLab, "See merge request shop/shop!12"))
    assertEquals("feature/SHOP-9", History.mergedBranch(gitLab))
    assertEquals("Merge branch 'hotfix/v1.0.2'", title("Merge branch 'hotfix/v1.0.2'", "Task: SHOP-9"))
  }

  @Test
  fun `the settings of git-flow name the branches`() {
    val repository = repository()
    assertEquals(FlowConfig("main", "dev", "hotfix/", "", "origin", null), repository.config)
    repository.git.text("branch", "live")
    for ((key, value) in listOf("branch.master" to "live", "branch.develop" to "main", "prefix.hotfix" to "fix/", "prefix.versiontag" to "v")) {
      repository.git.text("config", "gitflow.$key", value)
    }
    assertEquals(FlowConfig("live", "main", "fix/", "v", "origin", null), repository.config)
    assertEquals("1.0.2", Branches(repository.git, repository.config).nextVersion())
    assertNull(repository(develop = false).config.develop)
  }

  @Test
  fun `a hotfix goes to the production branch, the tag and the develop branch`() {
    val repository = repository()
    val git = repository.git
    // The start uses the production branch, also from another branch with work that is not released.
    git.text("checkout", "dev")
    repository.commit("work.txt", "open", "Open work")
    git.text("push", "origin", "dev")
    assertEquals("v1.0.2", Branches(git, repository.config).nextVersion())
    assertTrue(HotfixStart(git, repository.config).start("v1.0.2", "SHOP-7", true, null, TestRepository.NEVER))
    assertEquals("hotfix/v1.0.2", git.currentBranch())
    assertNull(repository.read("work.txt"))
    assertNotNull(ProcessGit(repository.remote).commit("hotfix/v1.0.2"))
    assertEquals("v1.0.3", Branches(git, repository.config).nextVersion())
    repository.commit("a.txt", "a", "Fix a")
    val preview = HotfixFinish(git, repository.config, "hotfix/v1.0.2").preview()
    assertEquals(listOf("Fix a"), preview.commits.map { it.subject })
    assertTrue(preview.conflicts.isEmpty())
    assertTrue(repository.finish("hotfix/v1.0.2"))

    val remote = ProcessGit(repository.remote)
    assertEquals("a", repository.show("origin/main", "a.txt"))
    assertNull(repository.show("origin/main", "work.txt"))
    assertEquals("a", remote.text("show", "dev:a.txt"))
    assertEquals("open", remote.text("show", "dev:work.txt"))
    assertEquals(git.commit("main"), git.commit("v1.0.2"))
    assertEquals("tag", remote.text("cat-file", "-t", "v1.0.2"))
    assertNull(remote.commit("hotfix/v1.0.2"))
    assertNull(git.commit("refs/heads/hotfix/v1.0.2"))
    assertFalse(git.succeeds("config", "--get-regexp", "hotfix/v1.0.2"))
    assertEquals(setOf("SHOP-7"), repository.entry("v1.0.2").tasks)
    assertEquals("dev", git.currentBranch())
  }

  @Test
  fun `a version without a push counts for the next hotfix`() {
    val repository = repository()
    val git = repository.git
    assertTrue(HotfixStart(git, repository.config).start("v1.0.2", "", false, null, TestRepository.NEVER))
    repository.commit("a.txt", "a", "Fix a")
    assertTrue(HotfixFinish(git, repository.config, "hotfix/v1.0.2").finish(false, TestRepository.NEVER))
    val branches = Branches(git, repository.config)
    assertEquals("v1.0.3", branches.nextVersion())
    assertEquals("refs/heads/main", branches.productionRef())
    git.text("push", "origin", "main")
    assertEquals("refs/remotes/origin/main", branches.productionRef())
  }

  @Test
  fun `a repository without a develop branch changes only the production branch`() {
    val repository = repository(develop = false)
    repository.hotfix("v1.0.2", "a.txt", "a")
    assertEquals("main", repository.git.currentBranch())
    assertEquals(listOf("v1.0.2", "v1.0.1"), repository.history.entries.map { it.title })
  }

  @Test
  fun `the undo of a version keeps the merge request after it`() {
    val repository = repository()
    repository.hotfix("v1.0.2", "a.txt", "broken")
    repository.mergeRequest("feature/SHOP-9", "b.txt", "work of a colleague")
    val history = repository.history
    assertEquals(listOf("Merge branch 'feature/SHOP-9' into 'main'", "v1.0.2", "v1.0.1"), history.entries.map { it.title })
    assertNull(history.entries[0].deliveredIn)
    assertEquals(listOf("Change a.txt"), history.entries[1].ownCommits.map { it.subject })

    // A local file must not get into the commit.
    repository.write(".DS_Store", "x")
    assertTrue(repository.apply("v1.0.3", PlanStep.Undo(history.entries[1].change!!)))
    assertNull(repository.read("a.txt"))
    assertEquals("work of a colleague", repository.read("b.txt"))
    assertTrue(repository.finish("hotfix/v1.0.3"))
    assertNull(repository.show("main", ".DS_Store"))
    assertTrue(repository.entry("v1.0.2").isUndone)
    assertFalse(repository.entry("v1.0.3").isUndone)
    assertEquals("v1.0.3", repository.history.entries[1].deliveredIn)

    // The redo brings only this version back.
    assertTrue(repository.apply("v1.0.4", PlanStep.Redo(repository.entry("v1.0.2").change!!)))
    assertTrue(repository.finish("hotfix/v1.0.4"))
    assertEquals("broken", repository.show("main", "a.txt"))
    assertFalse(repository.entry("v1.0.2").isUndone)
  }

  @Test
  fun `go back makes the files equal to the version`() {
    val repository = repository()
    repository.hotfix("v1.0.2", "a.txt", "2")
    repository.hotfix("v1.0.3", "a.txt", "3")
    repository.mergeRequest("feature/x", "b.txt", "b")
    val target = repository.entry("v1.0.2")
    assertEquals(2, repository.history.after(target).size)
    assertTrue(repository.apply("v1.0.4", PlanStep.Return(target.commit.hash, "v1.0.2")))
    assertTrue(repository.finish("hotfix/v1.0.4"))
    assertEquals(repository.git.text("rev-parse", "v1.0.2^{tree}"), repository.git.text("rev-parse", "main^{tree}"))
    assertEquals(listOf(false, true, true, false, false), repository.history.entries.map { it.isUndone })
    // Forward again, with the newer version.
    assertTrue(repository.apply("v1.0.5", PlanStep.Return(repository.entry("v1.0.3").commit.hash, "v1.0.3")))
    assertEquals("3", repository.read("a.txt"))
  }

  @Test
  fun `the plugin reads the reverts of git and of the hotfix script`() {
    val repository = repository()
    repository.hotfix("v1.0.2", "a.txt", "2")
    val git = repository.git
    val bad = repository.entry("v1.0.2").commit.hash
    repository.hotfix("v1.0.3", "a.txt", "", "REVERT LAST HOTFIX $bad")
    assertTrue(repository.entry("v1.0.2").isUndone)
    repository.hotfix("v1.0.4", "a.txt", "2", "REVERT LAST HOTFIX ${git.commit("v1.0.3")}")
    assertFalse(repository.entry("v1.0.2").isUndone)
    git.text("checkout", "main")
    git.text("revert", "--no-edit", "-m", "1", bad.let { git.commit("v1.0.4")!! })
    git.text("push", "origin", "main")
    assertTrue(repository.history.entries.first { it.title == "v1.0.4" }.isUndone || repository.entry("v1.0.2").isUndone)
  }

  @Test
  fun `a conflict goes to the user, and a cancel leaves the repository as before`() {
    val repository = repository()
    repository.hotfix("v1.0.2", "a.txt", "one\n")
    repository.hotfix("v1.0.3", "a.txt", "two\n")
    val git = repository.git
    val undo = PlanStep.Undo(repository.entry("v1.0.2").change!!)
    val result = ChangePlan(git, listOf(undo)).build("main")
    assertEquals(listOf("a.txt"), result.conflict)

    val refs = git.text("for-each-ref")
    assertFalse(repository.apply("v1.0.4", undo, resolver = { _, _ -> false }))
    assertEquals(refs, git.text("for-each-ref"))
    assertEquals("dev", git.currentBranch())
    assertEquals("", git.text("status", "--porcelain"))

    assertThrows(FlowException::class.java) {
      repository.apply("v1.0.4", undo, resolver = { ours, theirs ->
        assertEquals("hotfix/v1.0.4" to "Undo v1.0.2", ours to theirs)
        git.text("checkout", "--ours", "a.txt")
        git.text("add", "a.txt")
        true
      })
    }
    assertEquals(refs, git.text("for-each-ref"))
    assertEquals("dev", git.currentBranch())

    assertTrue(repository.apply("v1.0.4", undo, resolver = { _, _ ->
      repository.write("a.txt", "solved\n")
      git.text("add", "a.txt")
      true
    }))
    assertTrue(repository.finish("hotfix/v1.0.4"))
    assertEquals("solved\n", repository.show("main", "a.txt"))
    assertTrue(repository.entry("v1.0.2").isUndone)
  }

  @Test
  fun `two undos in the order of the versions have no conflict`() {
    val repository = repository()
    repository.hotfix("v1.0.2", "a.txt", "one\n")
    repository.hotfix("v1.0.3", "a.txt", "two\n")
    val steps = repository.history.entries.take(2).map { PlanStep.Undo(it.change!!) }
    assertTrue(repository.apply("v1.0.4", *steps.toTypedArray()))
    assertNull(repository.read("a.txt"))
    assertEquals(listOf("Undo v1.0.2", "Undo v1.0.3"), repository.git.text("log", "--format=%s", "main..").lines())
  }

  @Test
  fun `a finish with a conflict in develop goes on at the second call`() {
    val repository = repository()
    val git = repository.git
    git.text("checkout", "dev")
    repository.commit("a.txt", "dev\n", "Work")
    git.text("push", "origin", "dev")
    assertTrue(HotfixStart(git, repository.config).start("v1.0.2", "", false, null, TestRepository.NEVER))
    repository.commit("a.txt", "hotfix\n", "Fix")
    val finish = HotfixFinish(git, repository.config, "hotfix/v1.0.2")
    assertEquals(mapOf("dev" to listOf("a.txt")), finish.preview().conflicts)
    assertFalse(finish.finish(true, { _, _ -> false }))
    assertEquals("hotfix/v1.0.2", git.currentBranch())
    assertNull(ProcessGit(repository.remote).commit("v1.0.2"))
    val main = git.commit("main")
    assertTrue(finish.finish(true) { _, _ ->
      repository.write("a.txt", "both\n")
      git.text("add", "a.txt")
      true
    })
    assertEquals(main, git.commit("main"))
    assertEquals("both\n", repository.show("origin/dev", "a.txt"))
    assertEquals("hotfix\n", repository.show("origin/main", "a.txt"))
  }

  @Test
  fun `the changes of a task come from its branch and its commits`() {
    val repository = repository()
    val git = repository.git
    git.text("checkout", "-b", "feature/SHOP-1", "main")
    repository.commit("one.txt", "1", "First part")
    repository.commit("two.txt", "2", "Second part")
    assertTrue(HotfixStart(git, repository.config).start("v1.0.2", "", false, null, TestRepository.NEVER))
    repository.commit("other.txt", "x", "Something else")
    git.text("merge", "--no-ff", "-m", "Merge branch 'feature/SHOP-1' into hotfix/v1.0.2", "feature/SHOP-1")
    repository.commit("three.txt", "3", "SHOP-2 third part")
    assertTrue(repository.finish("hotfix/v1.0.2"))
    val entry = repository.entry("v1.0.2")
    assertEquals(setOf("SHOP-1", "SHOP-2"), entry.tasks)

    val changes = repository.history.changes(setOf("SHOP-1"))
    assertEquals(listOf("feature/SHOP-1" to true, "Something else" to false), changes.map { it.change.title to it.isSure })
    assertTrue(repository.apply("v1.0.3", PlanStep.Undo(changes[0].change)))
    assertEquals(listOf(null, null, "3", "x"), listOf("one.txt", "two.txt", "three.txt", "other.txt").map(repository::read))
  }

  @Test
  fun `a task branch with production commits gives its own commits only`() {
    val repository = repository()
    val git = repository.git
    git.text("checkout", "-b", "feature/SHOP-1", "main")
    repository.commit("one.txt", "1", "SHOP-1 one")
    repository.hotfix("v1.0.2", "a.txt", "a")
    // The hotfix starts before the task branch gets the newer production commits.
    git.text("checkout", "-b", "hotfix/v1.0.3", "v1.0.1")
    git.text("checkout", "feature/SHOP-1")
    git.text("merge", "--no-ff", "-m", "Merge branch 'main' into feature/SHOP-1", "main")
    git.text("checkout", "hotfix/v1.0.3")
    git.text("merge", "--no-ff", "-m", "Merge branch 'feature/SHOP-1' into hotfix/v1.0.3", "feature/SHOP-1")
    assertTrue(repository.finish("hotfix/v1.0.3"))
    val changes = repository.history.changes(setOf("SHOP-1"))
    assertTrue(repository.apply("v1.0.4", *changes.map { PlanStep.Undo(it.change) }.toTypedArray()))
    assertNull(repository.read("one.txt"))
    assertEquals("a", repository.read("a.txt"))
  }

  @Test
  fun `the operations stop before they can lose something`() {
    val repository = repository()
    val git = repository.git
    val start = HotfixStart(git, repository.config)
    assertThrows(FlowException::class.java) { start.start("v1.0.1", "", false, null, TestRepository.NEVER) }
    assertThrows(FlowException::class.java) { start.start("a..b", "", false, null, TestRepository.NEVER) }
    assertTrue(start.start("v1.0.2", "", false, null, TestRepository.NEVER))
    assertThrows(FlowException::class.java) { repository.finish("hotfix/v1.0.2") }
    repository.commit("a.txt", "a", "Fix")
    repository.write("a.txt", "changed")
    assertTrue(HotfixFinish(git, repository.config, "hotfix/v1.0.2").preview().isDirty)
    assertThrows(FlowException::class.java) { repository.finish("hotfix/v1.0.2") }
    git.text("checkout", "a.txt")
    // A hook can stop the operation.
    val hook = git.gitDir.resolve("hooks").createDirectories().resolve("pre-flow-hotfix-finish")
    hook.writeText("#!/bin/sh\n[ \"$1 $2 $3\" = \"v1.0.2 origin hotfix/v1.0.2\" ] && exit 3\n")
    hook.toFile().setExecutable(true)
    assertTrue(assertThrows(FlowException::class.java) { repository.finish("hotfix/v1.0.2") }.message!!.contains("3"))
    assertEquals(git.commit("v1.0.1"), git.commit("main"))
  }

  @Test
  fun `a branch with commits on both sides stops the start`() {
    val repository = repository()
    val git = repository.git
    repository.commit("a.txt", "a", "Pushed")
    git.text("push", "origin", "main")
    git.text("reset", "--hard", "HEAD~1")
    git.text("checkout", "dev")
    // The local branch is only behind, so the start takes the new commit.
    assertTrue(HotfixStart(git, repository.config).start("v1.0.2", "", false, null, TestRepository.NEVER))
    assertEquals("a", repository.read("a.txt"))
    git.text("checkout", "main")
    git.text("reset", "--hard", "HEAD~1")
    repository.commit("b.txt", "b", "Local")
    assertThrows(FlowException::class.java) { HotfixStart(git, repository.config).start("v1.0.3", "", false, null, TestRepository.NEVER) }
  }
}
