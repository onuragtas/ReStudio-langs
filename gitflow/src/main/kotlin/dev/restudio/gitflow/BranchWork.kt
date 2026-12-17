package dev.restudio.gitflow

import java.nio.file.Files

/** Merges in the working folder. The user solves the conflicts there. */
class FileMerge(private val git: FlowGit) {
  /**
   * Merges [source] into the branch [target] and stays on it. When the user stops, or on an error, the branch [back] is
   * the current one again.
   */
  fun run(target: String, source: String, message: List<String>, back: String, resolver: ConflictResolver): Boolean {
    if (git.currentBranch() != target) git.text("checkout", target)
    val output = git.run("merge", "--no-ff", "--no-edit", *message.flatMap { listOf("-m", it) }.toTypedArray(), source)
    if (output.exitCode == 0) return true
    if (git.text("ls-files", "--unmerged").isNotEmpty()) {
      if (resolver.resolve(target, source.removePrefix("refs/tags/")) && git.text("ls-files", "--unmerged").isEmpty()) {
        // The merge dialog can make the commit itself.
        if (Files.exists(git.root.resolve(git.text("rev-parse", "--git-path", "MERGE_HEAD")))) git.text("commit", "--no-edit")
        return true
      }
      git.run("merge", "--abort")
      git.run("checkout", back)
      return false
    }
    git.run("merge", "--abort")
    git.run("checkout", back)
    throw FlowException(output.error.trim().ifEmpty { output.out.trim() })
  }
}

/** Makes a branch of any kind. A hotfix has its own class, because it can have a plan. */
class BranchStart(private val git: FlowGit, private val config: FlowConfig) {
  private val branches = Branches(git, config)

  /** Where a branch of this [kind] can start. The first one is the usual one. */
  fun bases(kind: BranchKind): List<String> {
    val releases = branches.all().filter { config.kind(it)?.first == BranchKind.RELEASE }
    return when (kind) {
      BranchKind.FEATURE -> listOfNotNull(config.develop, config.production)
      BranchKind.BUGFIX -> listOfNotNull(config.develop, config.production) + releases
      BranchKind.RELEASE -> listOf(config.develop ?: config.production)
      BranchKind.HOTFIX -> listOf(config.production)
      // The newest version first. A support branch keeps an old version alive.
      BranchKind.SUPPORT -> git.text("tag", "--sort=-creatordate", "--merged", branches.productionRef()).lines().filter { it.isNotEmpty() }
    }
  }

  /** Makes the branch on [base], which is a branch, or a tag for a support branch. */
  fun start(kind: BranchKind, name: String, base: String, push: Boolean) {
    val branch = config.branch(kind, name)
    if (!HotfixStart.isValidBranch(branch)) throw FlowException(GitflowBundle.message("error.name", name))
    branches.fetch()
    val start = if (kind == BranchKind.SUPPORT) "refs/tags/$base" else "refs/heads/$base".also { branches.update(base) }
    if (git.commit(start) == null) throw FlowException(GitflowBundle.message("error.branch", base))
    if (git.commit("refs/heads/$branch") != null || branches.hasRemoteBranch(branch)) throw FlowException(GitflowBundle.message("error.branch.exists", branch))
    val tag = config.tag(name)
    if (kind.isVersion && git.commit("refs/tags/$tag") != null) throw FlowException(GitflowBundle.message("error.tag.exists", tag))
    val hooks = Hooks(git, config, kind)
    val args = arrayOf(if (kind.isVersion) tag else name, config.origin, branch, base)
    hooks.before("start", *args)
    git.text("checkout", "--no-track", "-b", branch, start)
    git.text("config", "--local", "gitflow.branch.$branch.base", base)
    hooks.after("start", *args)
    if (push) git.text("push", "--set-upstream", config.origin, "refs/heads/$branch:refs/heads/$branch")
  }
}

/** The finish of a feature or of a bugfix: a merge into the branch from which it started. It makes no version. */
class FeatureFinish(private val git: FlowGit, private val config: FlowConfig, private val branch: String) : BranchFinish {
  private val branches = Branches(git, config)
  private val kind = config.kind(branch)?.first?.takeIf { it == BranchKind.FEATURE || it == BranchKind.BUGFIX }
    ?: throw FlowException(GitflowBundle.message("error.no.feature", branch))
  val target: String = branches.base(branch)

  override fun preview(): FinishPreview {
    branches.fetch()
    return BranchMerge(git, config, branch, target).previewFetched()
  }

  override fun finish(push: Boolean, resolver: ConflictResolver): Boolean {
    git.requireClean()
    val tip = git.commit("refs/heads/$branch") ?: throw FlowException(GitflowBundle.message("error.branch", branch))
    if (tip in git.text("rev-list", "--first-parent", "--max-count=${History.LIMIT}", "refs/heads/$target").lines()) throw FlowException(GitflowBundle.message("error.no.commits", branch))
    val hooks = Hooks(git, config, kind)
    val args = arrayOf(config.kind(branch)!!.second, config.origin, branch)
    hooks.before("finish", *args)
    if (!git.isAncestor(tip, "refs/heads/$target") && !FileMerge(git).run(target, branch, listOf("Merge branch '$branch' into $target"), branch, resolver)) return false
    hooks.after("finish", *args)
    if (push) git.text("push", config.origin, "refs/heads/$target:refs/heads/$target")
    if (git.currentBranch() != target) git.text("checkout", target)
    if (push && branches.hasRemoteBranch(branch)) git.run("push", config.origin, "--delete", "refs/heads/$branch")
    git.text("branch", "-D", branch)
    git.run("config", "--local", "--remove-section", "gitflow.branch.$branch")
    return true
  }
}

/**
 * Merges the branch [source] into [target], and the two stay. It sends a feature to a test server, and it brings the
 * production branch to the environment branches. Without a conflict, the working folder and the current branch do not change.
 */
class BranchMerge(private val git: FlowGit, private val config: FlowConfig, private val source: String, private val target: String) {
  private val branches = Branches(git, config)

  fun preview(): FinishPreview {
    branches.fetch()
    return previewFetched()
  }

  fun previewFetched(): FinishPreview {
    listOf(source, target).forEach(branches::update)
    val tip = tip(source)
    val ours = tip(target)
    val conflicts = if (git.isAncestor(tip, ours)) emptyList() else Merges.tree(git, ours, tip).conflicts
    val isDirty = git.text("status", "--porcelain", "--untracked-files=no").isNotEmpty()
    return FinishPreview(source, "", git.log("$ours..$tip"), isDirty, if (conflicts.isEmpty()) emptyMap() else mapOf(target to conflicts))
  }

  fun run(push: Boolean, resolver: ConflictResolver): Boolean {
    branches.fetch()
    listOf(source, target).forEach(branches::update)
    val tip = tip(source)
    val ours = tip(target)
    val before = git.currentBranch() ?: git.text("rev-parse", "HEAD")
    if (!git.isAncestor(tip, ours)) {
      val message = "Merge branch '$source' into $target"
      val tree = Merges.tree(git, ours, tip)
      if (tree.conflicts.isEmpty() && before != target) {
        git.text("branch", "--force", target, git.text("commit-tree", tree.hash, "-p", ours, "-p", tip, "-m", message))
      }
      else {
        git.requireClean()
        if (!FileMerge(git).run(target, source, listOf(message), before, resolver)) return false
        if (before != target) git.text("checkout", before)
      }
    }
    if (push) {
      val output = git.run("push", config.origin, "refs/heads/$target:refs/heads/$target")
      if (output.exitCode != 0) {
        // A colleague was faster. The local branch must not keep a merge that the server does not have.
        if (before != target) git.run("branch", "--force", target, ours)
        throw FlowException(output.error.trim().ifEmpty { output.out.trim() })
      }
    }
    return true
  }

  private fun tip(branch: String): String = git.commit("refs/heads/$branch") ?: throw FlowException(GitflowBundle.message("error.branch", branch))
}

/**
 * Brings the work of the branch [source] into a hotfix. A branch that started at the develop branch also has the work of
 * other people. Then only its own difference goes into the hotfix, as one commit.
 */
class FeatureTake(private val git: FlowGit, private val config: FlowConfig, private val source: String) {
  private val branches = Branches(git, config)

  /** [base] is where the own work starts. It is null when a merge brings nothing else. */
  class Work(val tip: String, val base: String?, val commits: List<FlowCommit>)

  fun work(): Work {
    branches.update(source)
    val tip = git.commit("refs/heads/$source") ?: throw FlowException(GitflowBundle.message("error.branch", source))
    val production = branches.productionRef()
    val develop = config.develop?.let { name -> git.commit("refs/remotes/${config.origin}/$name") ?: git.commit("refs/heads/$name") }
    if (develop != null) {
      // After the finish of the feature, the develop branch has its commits. The work starts before that merge.
      val merge = if (git.isAncestor(tip, develop)) git.text("rev-list", "--first-parent", "--ancestry-path", "$tip..$develop").lines().lastOrNull { it.isNotEmpty() } else null
      val base = git.run("merge-base", merge?.let { "$it^1" } ?: develop, tip).out.trim()
      if (base.isNotEmpty() && base != tip && !git.isAncestor(base, production)) return Work(tip, base, git.log("$base..$tip", "--no-merges"))
    }
    return Work(tip, null, git.log("$production..$tip"))
  }

  /** The files with a conflict in the hotfix [branch], or in a new hotfix for null. */
  fun conflicts(work: Work, branch: String?): List<String> {
    val ours = git.commit(branch?.let { "refs/heads/$it" } ?: branches.productionRef())!!
    return (if (work.base == null) Merges.tree(git, ours, work.tip) else Merges.tree(git, work.base, ours, work.tip)).conflicts
  }

  /** Puts the work into the hotfix [branch] and checks it out. With [isNew], the branch starts at the production branch. */
  fun run(branch: String, isNew: Boolean, push: Boolean, resolver: ConflictResolver): Boolean {
    git.requireClean()
    val before = git.currentBranch() ?: git.text("rev-parse", "HEAD")
    branches.fetch()
    val work = work()
    if (work.commits.isEmpty()) throw FlowException(GitflowBundle.message("error.take.empty", source))
    if (isNew) HotfixStart(git, config).start(config.hotfixVersion(branch)!!, "", false, null, resolver) else branches.update(branch)
    var finished = false
    try {
      finished = if (work.base == null) FileMerge(git).run(branch, source, listOf("Merge branch '$source' into $branch"), before, resolver)
      else copy(work.tip, work.base, branch, work.commits, resolver)
    }
    finally {
      if (!finished) {
        git.run("reset", "--merge")
        git.run("checkout", before)
        if (isNew) {
          git.run("branch", "-D", branch)
          git.run("config", "--local", "--remove-section", "gitflow.branch.$branch")
        }
      }
    }
    if (finished && push) git.text("push", "--set-upstream", config.origin, "refs/heads/$branch:refs/heads/$branch")
    return finished
  }

  private fun copy(tip: String, base: String, branch: String, commits: List<FlowCommit>, resolver: ConflictResolver): Boolean {
    if (git.currentBranch() != branch) git.text("checkout", branch)
    // One commit with all the own work, so the user sees each conflict one time.
    val change = git.text("commit-tree", "$tip^{tree}", "-p", base, "-m", source)
    val output = git.run("cherry-pick", "--no-commit", change)
    if (output.exitCode != 0) {
      if (git.text("ls-files", "--unmerged").isEmpty()) throw FlowException(output.error.trim())
      if (!resolver.resolve(branch, source) || git.text("ls-files", "--unmerged").isNotEmpty()) return false
    }
    if (git.succeeds("diff", "--cached", "--quiet")) throw FlowException(GitflowBundle.message("error.take.empty", source))
    git.text("commit", "--no-verify", "-m", "Take branch '$source'", "-m", commits.asReversed().joinToString("\n") { "* ${it.subject}" })
    return true
  }
}
