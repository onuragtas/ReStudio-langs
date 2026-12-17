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
import java.nio.file.Files

/** The features, the releases and the test branches, against real repositories. */
class BranchWorkTest {
  @get:Rule
  val temp = TemporaryFolder()

  private fun repository(develop: Boolean = true, test: Boolean = true) = TestRepository(temp.newFolder().toPath(), develop).apply {
    if (test) {
      git.text("branch", "test")
      push()
    }
  }

  private val TestRepository.server get() = ProcessGit(remote)

  private fun TestRepository.feature(name: String, path: String, base: String, text: String = name) {
    BranchStart(git, config).start(BranchKind.FEATURE, name, base, false)
    commit(path, text, "$name: change $path")
  }

  @Test
  fun `the kinds and the test branches come from the settings`() {
    val repository = repository()
    assertEquals(listOf("test"), repository.config.environments)
    assertEquals(BranchKind.FEATURE to "SHOP-1/search", repository.config.kind("feature/SHOP-1/search"))
    assertNull(repository.config.kind("feature/"))
    assertNull(repository.config.kind("test"))
    repository.git.text("config", "gitflow.prefix.feature", "f-")
    repository.git.text("branch", "demo")
    repository.git.text("config", FlowConfig.ENVIRONMENTS, "demo test gone main")
    assertEquals(BranchKind.FEATURE to "x", repository.config.kind("f-x"))
    assertEquals(listOf("demo", "test"), repository.config.environments)
  }

  @Test
  fun `the next release raises the second number`() {
    assertEquals("v1.3.0", VersionNumber.nextRelease(listOf("v1.2.7", "v1.1.9")))
    assertEquals("2.4", VersionNumber.nextRelease(listOf("2.3")))
    assertNull(VersionNumber.nextRelease(listOf("latest")))
  }

  @Test
  fun `a feature starts at the selected branch and goes back to it`() {
    val repository = repository()
    val git = repository.git
    assertEquals(listOf("dev", "main"), BranchStart(git, repository.config).bases(BranchKind.FEATURE))
    repository.feature("SHOP-1", "a.txt", "dev")
    assertEquals("feature/SHOP-1", git.currentBranch())
    assertEquals("dev", FeatureFinish(git, repository.config, "feature/SHOP-1").target)
    assertEquals(1, FeatureFinish(git, repository.config, "feature/SHOP-1").preview().commits.size)
    assertTrue(FeatureFinish(git, repository.config, "feature/SHOP-1").finish(true, TestRepository.NEVER))
    assertEquals("SHOP-1", repository.server.text("show", "dev:a.txt"))
    assertNull(repository.show("main", "a.txt"))
    assertEquals("dev", git.currentBranch())
    assertNull(git.commit("refs/heads/feature/SHOP-1"))

    repository.feature("SHOP-2", "b.txt", "main")
    assertTrue(FeatureFinish(git, repository.config, "feature/SHOP-2").finish(false, TestRepository.NEVER))
    assertEquals("SHOP-2", repository.show("main", "b.txt"))
  }

  @Test
  fun `a finish needs a commit and a good name`() {
    val repository = repository()
    BranchStart(repository.git, repository.config).start(BranchKind.FEATURE, "empty", "dev", false)
    assertThrows(FlowException::class.java) { FeatureFinish(repository.git, repository.config, "feature/empty").finish(false, TestRepository.NEVER) }
    assertThrows(FlowException::class.java) { FeatureFinish(repository.git, repository.config, "test") }
    assertThrows(FlowException::class.java) { BranchStart(repository.git, repository.config).start(BranchKind.FEATURE, "a..b", "dev", false) }
    assertThrows(FlowException::class.java) { BranchStart(repository.git, repository.config).start(BranchKind.FEATURE, "empty", "dev", false) }
  }

  @Test
  fun `a release makes the tag and goes to the develop branch`() {
    val repository = repository()
    val git = repository.git
    repository.feature("SHOP-1", "a.txt", "dev")
    FeatureFinish(git, repository.config, "feature/SHOP-1").finish(false, TestRepository.NEVER)
    assertEquals("v1.1.0", Branches(git, repository.config).nextRelease())
    BranchStart(git, repository.config).start(BranchKind.RELEASE, "v1.1.0", "dev", true)
    assertEquals("v1.2.0", Branches(git, repository.config).nextRelease())
    repository.commit("notes.txt", "n", "Write the notes")
    assertTrue(HotfixFinish(git, repository.config, "release/v1.1.0").finish(true, TestRepository.NEVER))
    for (branch in listOf("main", "dev", "v1.1.0")) {
      assertEquals("SHOP-1", repository.server.text("show", "$branch:a.txt"))
      assertEquals("n", repository.server.text("show", "$branch:notes.txt"))
    }
    assertNull(repository.server.commit("release/v1.1.0"))
    assertEquals("v1.1.0", repository.history.entries.first().title)
  }

  @Test
  fun `a support branch starts at an old version`() {
    val repository = repository()
    repository.hotfix("v1.0.2", "a.txt", "a")
    assertEquals(setOf("v1.0.1", "v1.0.2"), BranchStart(repository.git, repository.config).bases(BranchKind.SUPPORT).toSet())
    BranchStart(repository.git, repository.config).start(BranchKind.SUPPORT, "1.0", "v1.0.1", false)
    assertEquals(repository.git.commit("v1.0.1"), repository.git.commit("support/1.0"))
    assertFalse("support/1.0" in Branches(repository.git, repository.config).work())
  }

  @Test
  fun `work goes to the test branch and the folder stays as it is`() {
    val repository = repository()
    val git = repository.git
    repository.feature("SHOP-1", "a.txt", "main")
    repository.write("a.txt", "not committed")
    val merge = BranchMerge(git, repository.config, "feature/SHOP-1", "test")
    assertEquals(1, merge.preview().commits.size)
    assertTrue(merge.run(true, TestRepository.NEVER))
    assertEquals("SHOP-1", repository.server.text("show", "test:a.txt"))
    assertEquals("feature/SHOP-1", git.currentBranch())
    assertEquals("not committed", repository.read("a.txt"))
    assertTrue(merge.preview().commits.isEmpty())
    // The second time brings only the new commit, also when a colleague was there.
    repository.commit("a.txt", "more", "SHOP-1: more")
    val colleague = temp.newFolder().toPath()
    ProcessGit(colleague).text("clone", repository.remote.toString(), ".")
    TestRepositoryFiles(colleague).commitTo("test", "c.txt", "colleague")
    assertTrue(merge.run(true, TestRepository.NEVER))
    assertEquals("more", repository.server.text("show", "test:a.txt"))
    assertEquals("colleague", repository.server.text("show", "test:c.txt"))
  }

  @Test
  fun `a conflict with the test branch comes back to the same branch`() {
    val repository = repository()
    val git = repository.git
    repository.feature("one", "a.txt", "main")
    BranchMerge(git, repository.config, "feature/one", "test").run(false, TestRepository.NEVER)
    repository.feature("two", "a.txt", "main")
    val merge = BranchMerge(git, repository.config, "feature/two", "test")
    assertEquals(mapOf("test" to listOf("a.txt")), merge.preview().conflicts)
    assertFalse(merge.run(true) { _, _ -> false })
    assertEquals("feature/two", git.currentBranch())
    assertEquals("one", repository.show("test", "a.txt"))
    assertTrue(merge.run(true) { _, _ ->
      repository.write("a.txt", "both")
      git.text("add", "a.txt")
      true
    })
    assertEquals("feature/two", git.currentBranch())
    assertEquals("two", repository.read("a.txt"))
    assertEquals("both", repository.server.text("show", "test:a.txt"))
  }

  @Test
  fun `a rejected push leaves no merge behind`() {
    val repository = repository()
    val git = repository.git
    repository.feature("one", "a.txt", "main")
    val before = git.commit("test")
    repository.remote.resolve("hooks").let { hooks ->
      Files.createDirectories(hooks)
      hooks.resolve("update").toFile().apply { writeText("#!/bin/sh\nexit 1\n"); setExecutable(true) }
    }
    assertThrows(FlowException::class.java) { BranchMerge(git, repository.config, "feature/one", "test").run(true, TestRepository.NEVER) }
    assertEquals(before, git.commit("test"))
  }

  @Test
  fun `the test branch gets the production branch`() {
    val repository = repository()
    repository.hotfix("v1.0.2", "a.txt", "fixed")
    assertTrue(BranchMerge(repository.git, repository.config, "main", "test").run(true, TestRepository.NEVER))
    assertEquals("fixed", repository.server.text("show", "test:a.txt"))
  }

  @Test
  fun `a hotfix takes a feature from the production branch with a merge`() {
    val repository = repository()
    val git = repository.git
    repository.feature("SHOP-1", "a.txt", "main")
    val take = FeatureTake(git, repository.config, "feature/SHOP-1")
    assertNull(take.work().base)
    assertTrue(take.run("hotfix/v1.0.2", true, false, TestRepository.NEVER))
    assertEquals("hotfix/v1.0.2", git.currentBranch())
    assertTrue(HotfixFinish(git, repository.config, "hotfix/v1.0.2").finish(false, TestRepository.NEVER))
    assertEquals("SHOP-1", repository.show("v1.0.2", "a.txt"))
    assertThrows(FlowException::class.java) { take.run("hotfix/v1.0.3", true, false, TestRepository.NEVER) }
  }

  @Test
  fun `a hotfix takes only the own work of a feature from the develop branch`() {
    for (finishFirst in listOf(false, true)) {
      val repository = repository()
      val git = repository.git
      git.text("checkout", "dev")
      repository.commit("open.txt", "open", "Work of a colleague")
      git.text("push", "origin", "dev")
      repository.feature("SHOP-1", "a.txt", "dev")
      repository.commit("b.txt", "b", "SHOP-1: second part")
      git.text("branch", "feature/kept")
      if (finishFirst) {
        FeatureFinish(git, repository.config, "feature/SHOP-1").finish(true, TestRepository.NEVER)
        repository.commit("later.txt", "later", "Later work")
      }
      val take = FeatureTake(git, repository.config, "feature/kept")
      assertEquals(listOf("SHOP-1: second part", "SHOP-1: change a.txt"), take.work().commits.map { it.subject })
      assertTrue(take.run("hotfix/v1.0.2", true, false, TestRepository.NEVER))
      assertEquals("b", repository.read("b.txt"))
      assertNull(repository.read("open.txt"))
      assertNull(repository.read("later.txt"))
      assertTrue(HotfixFinish(git, repository.config, "hotfix/v1.0.2").finish(false, TestRepository.NEVER))
      assertEquals(setOf("SHOP-1"), repository.history.entries.first().tasks)
      assertEquals("open", repository.show("dev", "open.txt"))
    }
  }

  @Test
  fun `a stopped conflict removes the new hotfix`() {
    val repository = repository()
    val git = repository.git
    repository.feature("SHOP-1", "a.txt", "main")
    repository.hotfix("v1.0.2", "a.txt", "other")
    git.text("checkout", "feature/SHOP-1")
    val take = FeatureTake(git, repository.config, "feature/SHOP-1")
    assertEquals(listOf("a.txt"), take.conflicts(take.work(), null))
    assertFalse(take.run("hotfix/v1.0.3", true, false) { _, _ -> false })
    assertEquals("feature/SHOP-1", git.currentBranch())
    assertNull(git.commit("refs/heads/hotfix/v1.0.3"))
    assertFalse(git.succeeds("config", "--get-regexp", "hotfix/v1.0.3"))
    assertNotNull(git.commit("feature/SHOP-1"))
  }

  @Test
  fun `each server has its own page for a merge request`() {
    val root = temp.newFolder().toPath()
    fun page(remote: String) = MergeRequest.page(remote, root, "feature/a b", "main")
    assertEquals("https://github.com/shop/web/compare/main...feature/a%20b?expand=1", page("git@github.com:shop/web.git"))
    assertEquals("https://github.com/shop/web/compare/main...feature/a%20b?expand=1", page("https://ada:secret@github.com/shop/web.git"))
    assertEquals(
      "https://git.example.com/group/web/-/merge_requests/new?merge_request%5Bsource_branch%5D=feature%2Fa%20b&merge_request%5Btarget_branch%5D=main",
      page("ssh://git@git.example.com:2222/group/web.git"),
    )
    assertEquals("http://gitlab.local:8080/a/b/-/merge_requests", page("http://gitlab.local:8080/a/b.git")!!.substringBefore("/new"))
    assertEquals("https://bitbucket.org/shop/web/pull-requests/new?source=feature%2Fa%20b&dest=main", page("git@bitbucket.org:shop/web.git"))
    assertEquals("https://dev.azure.com/shop/app/_git/web/pullrequestcreate?sourceRef=feature%2Fa%20b&targetRef=main", page("git@ssh.dev.azure.com:v3/shop/app/web"))
    assertEquals("https://codeberg.org/shop/web/compare/main...feature/a%20b", page("https://codeberg.org/shop/web"))
    assertNull(page(root.toString()))
    Files.createDirectories(root.resolve(".github"))
    assertEquals("https://git.example.com/shop/web/compare/main...feature/a%20b?expand=1", page("git@git.example.com:shop/web.git"))
  }

  /** The clone of a colleague. */
  private class TestRepositoryFiles(private val folder: java.nio.file.Path) {
    fun commitTo(branch: String, path: String, text: String) {
      val git = ProcessGit(folder)
      git.text("checkout", branch)
      folder.resolve(path).toFile().writeText(text)
      git.text("add", path)
      git.text("commit", "-m", "Work of a colleague")
      git.text("push", "origin", branch)
    }
  }
}
