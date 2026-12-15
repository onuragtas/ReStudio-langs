package dev.restudio.gitflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.random.Random

/** Runs random orders of versions, merge requests, undos, redos and returns, and compares the files with a simple model. */
class CombinationTest {
  @get:Rule
  val temp = TemporaryFolder()

  /** The files after a step, and the difference that the step made. */
  private class Step(val before: Set<String>, val after: Set<String>, val own: String?)

  @Test
  fun `the files and the states are right after each combination`() {
    for (seed in 1..(System.getenv("RESTUDIO_GITFLOW_SEEDS")?.toInt() ?: 4)) check(seed)
  }

  private fun check(seed: Int) {
    val random = Random(seed)
    val repository = TestRepository(temp.newFolder().toPath())
    val git = repository.git
    val steps = LinkedHashMap<String, Step>()
    val log = mutableListOf("seed $seed")
    var files = setOf("base.txt")
    steps[git.text("rev-parse", "main")] = Step(emptySet(), files, "base.txt")

    repeat(16) { number ->
      val history = repository.history
      val before = files
      val possible = history.entries.filter { it.change != null }
      val done = possible.filter { !it.isUndone }
      val undone = possible.filter { it.isUndone }
      var own: String? = null
      val plan: List<PlanStep>
      when (val action = if (number < 4) number % 2 else random.nextInt(8)) {
        0, 1 -> {
          own = "file$number.txt"
          files = files + own
          plan = emptyList()
          if (action == 0) repository.hotfix(Branches(git, repository.config).nextVersion()!!, own, own)
          else repository.mergeRequest("feature/SHOP-$number", own, own)
          log += if (action == 0) "version with $own" else "merge request with $own"
        }
        2, 3, 4 -> {
          // The newest one goes first, as in the IDE.
          val chosen = done.filter { random.nextInt(3) == 0 }.ifEmpty { done.take(1) }.take(3)
          plan = chosen.map { PlanStep.Undo(it.change!!) }
          for (entry in chosen) steps.getValue(entry.commit.hash).let { files = files - (it.after - it.before) + (it.before - it.after) }
        }
        5, 6 -> {
          val chosen = undone.filter { random.nextBoolean() }.take(3).asReversed()
          plan = chosen.map { PlanStep.Redo(it.change!!) }
          for (entry in chosen) steps.getValue(entry.commit.hash).let { files = files - (it.before - it.after) + (it.after - it.before) }
        }
        else -> {
          val entry = history.entries.drop(1).random(random)
          plan = listOf(PlanStep.Return(entry.commit.hash, entry.title))
          files = steps.getValue(entry.commit.hash).after
        }
      }
      if (plan.isNotEmpty()) {
        log += plan.joinToString { it.title }
        val version = Branches(git, repository.config).nextVersion()!!
        val start = HotfixStart(git, repository.config)
        if (files == before) {
          // The steps cancel each other, or the files are the same already.
          val result = ChangePlan(git, plan).build("refs/heads/main")
          assertEquals(log.joinToString("\n"), git.text("rev-parse", "main^{tree}"), git.text("rev-parse", "${result.tip}^{tree}"))
          return@repeat
        }
        assertTrue(start.start(version, "", false, ChangePlan(git, plan), TestRepository.NEVER))
        assertTrue(HotfixFinish(git, repository.config, "hotfix/$version").finish(true, TestRepository.NEVER))
      }
      else if (own == null) return@repeat
      steps[git.text("rev-parse", "main")] = Step(before, files, own)

      assertEquals(log.joinToString("\n"), files.sorted(), git.text("ls-tree", "-r", "--name-only", "origin/main").lines().sorted())
      val states = repository.history.entries.mapNotNull { entry -> steps.getValue(entry.commit.hash).own?.let { it to !entry.isUndone } }
      assertEquals(log.joinToString("\n"), states.map { (file) -> file to (file in files) }, states)
      assertEquals("", git.text("status", "--porcelain"))
    }
  }
}
