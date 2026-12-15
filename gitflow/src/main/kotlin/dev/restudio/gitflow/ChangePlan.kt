package dev.restudio.gitflow

/** One commit of a plan. The title goes to the commit message. */
sealed interface PlanStep {
  val title: String
  val marker: String

  /** Takes [change] back. The other changes stay. */
  data class Undo(val change: Change) : PlanStep {
    override val title: String get() = "Undo ${change.title}"
    override val marker: String get() = Marker.UNDO.line(change.hash)
  }

  /** Brings [change] back after an undo. */
  data class Redo(val change: Change) : PlanStep {
    override val title: String get() = "Redo ${change.title}"
    override val marker: String get() = Marker.REDO.line(change.hash)
  }

  /** Makes the files equal to the files of the version [name]. The later changes go away, also the ones without a version. */
  data class Return(val hash: String, val name: String) : PlanStep {
    override val title: String get() = "Go back to $name"
    override val marker: String get() = Marker.RETURN.line(hash)
  }

  val message: String get() = "$title\n\n$marker"
}

/** The result of a plan without a change of the working folder. [tip] has the commits of the steps before the conflict. */
class PlanResult(val start: String, val tip: String, val done: Int, val conflict: List<String>) {
  val hasConflict: Boolean get() = conflict.isNotEmpty()
}

/**
 * Undoes, redoes and goes back. The commits are made in the object database of Git, so the files of the user stay and no
 * local file gets into a commit. Only a step with a conflict needs the working folder.
 */
class ChangePlan(private val git: FlowGit, val steps: List<PlanStep>) {
  /** Makes the commits on top of [start], until a step has a conflict. No branch has the commits yet. */
  fun build(start: String): PlanResult {
    val first = git.commit(start) ?: throw FlowException(GitflowBundle.message("error.branch", start))
    var tip = first
    for ((index, step) in steps.withIndex()) {
      val tree = when (step) {
        is PlanStep.Return -> MergeTree(git.text("rev-parse", "${step.hash}^{tree}"), emptyList())
        is PlanStep.Undo -> Merges.tree(git, step.change.hash, tip, step.change.base)
        is PlanStep.Redo -> Merges.tree(git, step.change.base, tip, step.change.hash)
      }
      if (tree.conflicts.isNotEmpty()) return PlanResult(first, tip, index, tree.conflicts)
      // The change is not in the files any more, for example after an undo by hand.
      if (tree.hash == git.text("rev-parse", "$tip^{tree}")) continue
      tip = git.text("commit-tree", tree.hash, "-p", tip, "-m", step.message)
    }
    return PlanResult(first, tip, steps.size, emptyList())
  }

  /**
   * Makes the [branch] with the commits of the plan and checks it out. A conflict goes to [resolver]. When the user does
   * not solve it, the branch goes away and the repository is as before. The result is false then.
   */
  fun apply(start: String, branch: String, resolver: ConflictResolver): Boolean {
    val result = build(start)
    if (!result.hasConflict && result.tip == result.start) throw FlowException(GitflowBundle.message("error.plan.empty"))
    git.requireClean()
    val before = git.currentBranch() ?: git.text("rev-parse", "HEAD")
    git.text("checkout", "--no-track", "-b", branch, result.tip)
    var finished = false
    try {
      finished = !result.hasConflict || steps.drop(result.done).all { applyInFiles(it, branch, resolver) }
      if (finished && git.commit("HEAD") == git.commit(start)) {
        // The user kept the current content in each conflict.
        finished = false
        throw FlowException(GitflowBundle.message("error.plan.kept"))
      }
    }
    finally {
      if (!finished) {
        git.run("reset", "--merge")
        git.run("checkout", before)
        git.run("branch", "-D", branch)
      }
    }
    return finished
  }

  private fun applyInFiles(step: PlanStep, branch: String, resolver: ConflictResolver): Boolean {
    val (command, change) = when (step) {
      is PlanStep.Undo -> "revert" to step.change
      is PlanStep.Redo -> "cherry-pick" to step.change
      is PlanStep.Return -> {
        git.text("restore", "--source=${step.hash}", "--staged", "--worktree", "--", ":/")
        return commit(step)
      }
    }
    val mainline = if (change.isMerge) arrayOf("-m", "1") else emptyArray()
    val output = git.run(command, "--no-commit", *mainline, change.hash)
    if (output.exitCode != 0) {
      if (git.text("ls-files", "--unmerged").isEmpty()) throw FlowException(output.error.trim())
      if (!resolver.resolve(branch, step.title) || git.text("ls-files", "--unmerged").isNotEmpty()) return false
    }
    return commit(step)
  }

  private fun commit(step: PlanStep): Boolean {
    if (!git.succeeds("diff", "--cached", "--quiet")) git.text("commit", "--no-verify", "-m", step.title, "-m", step.marker)
    // Git keeps the state of a revert without a commit.
    git.run("revert", "--quit")
    return true
  }
}

/** The files after a merge. With [conflicts], the files have conflict marks. */
class MergeTree(val hash: String, val conflicts: List<String>)

/** Merges in the object database, without the working folder. */
object Merges {
  /** Adds the difference from [base] to [theirs] to the commit [ours]. */
  fun tree(git: FlowGit, base: String, ours: String, theirs: String): MergeTree = result(git.run("merge-tree", *OPTIONS, "--merge-base=$base", ours, theirs))

  /** Merges the commit [theirs] into the commit [ours]. */
  fun tree(git: FlowGit, ours: String, theirs: String): MergeTree = result(git.run("merge-tree", *OPTIONS, ours, theirs))

  private fun result(output: GitOutput): MergeTree = when (output.exitCode) {
    0 -> MergeTree(output.lines.first(), emptyList())
    1 -> MergeTree(output.lines.first(), output.lines.drop(1).distinct())
    else -> throw FlowException(GitflowBundle.message("error.merge.tree", output.error.trim()))
  }

  private val OPTIONS = arrayOf("--write-tree", "--name-only", "--no-messages")
}
