package dev.restudio.gitflow

import java.nio.file.Files
import java.nio.file.Path

/** Updates the local branches before an operation. */
class Branches(private val git: FlowGit, private val config: FlowConfig) {
  private val hasRemote = config.origin in git.run("remote").lines

  fun fetch() {
    if (hasRemote) git.text("fetch", "--prune", "--tags", config.origin)
  }

  /** Takes the new commits of the remote branch. An error tells about a branch with commits on both sides. */
  fun update(branch: String) {
    val remote = "refs/remotes/${config.origin}/$branch"
    if (git.commit(remote) == null) return
    if (git.commit("refs/heads/$branch") == null) {
      git.text("branch", branch, remote)
      return
    }
    val (ahead, behind) = git.text("rev-list", "--left-right", "--count", "refs/heads/$branch...$remote").split(Regex("\\s+")).map(String::toInt)
    if (behind == 0) return
    if (ahead > 0) throw FlowException(GitflowBundle.message("error.diverged", branch, ahead, behind))
    if (git.currentBranch() == branch) git.text("merge", "--ff-only", remote) else git.text("fetch", ".", "$remote:refs/heads/$branch")
  }

  fun hasRemoteBranch(branch: String): Boolean = git.commit("refs/remotes/${config.origin}/$branch") != null

  fun hotfixVersions(): List<String> =
    git.text("for-each-ref", "--format=%(refname)", "refs/heads/${config.hotfixPrefix}**", "refs/remotes/${config.origin}/${config.hotfixPrefix}**").lines()
      .mapNotNull { config.hotfixVersion(it.removePrefix("refs/heads/").removePrefix("refs/remotes/${config.origin}/")) }.distinct()

  /** The remote production branch when it has all the local commits, else the local one. A finish without a push is only local. */
  fun productionRef(): String {
    val local = "refs/heads/${config.production}"
    val remote = "refs/remotes/${config.origin}/${config.production}"
    if (git.commit(remote) == null) return local
    return if (git.commit(local) == null || git.isAncestor(local, remote)) remote else local
  }

  /** The version to propose for the next hotfix. It follows the versions of the server and the ones that are only local. */
  fun nextVersion(): String? {
    val tags = listOf("refs/heads/${config.production}", "refs/remotes/${config.origin}/${config.production}")
      .filter { git.commit(it) != null }.flatMap { git.text("tag", "--merged", it).lines() }
    return VersionNumber.next(tags.filter { it.startsWith(config.tagPrefix) }.map { it.removePrefix(config.tagPrefix) }, hotfixVersions())
  }
}

/** Runs the hooks of git-flow (AVH edition), for example `pre-flow-hotfix-start`. */
class Hooks(private val git: FlowGit, private val config: FlowConfig) {
  fun before(action: String, vararg args: String) {
    val exitCode = run("pre-flow-hotfix-$action", args) ?: return
    if (exitCode != 0) throw FlowException(GitflowBundle.message("error.hook", "pre-flow-hotfix-$action", exitCode))
  }

  fun after(action: String, vararg args: String) {
    run("post-flow-hotfix-$action", args)
  }

  private fun run(name: String, args: Array<out String>): Int? {
    val file = (config.hooks?.let { git.root.resolve(it) } ?: git.gitDir.resolve("hooks")).resolve(name)
    if (!Files.isExecutable(file) || Files.isDirectory(file)) return null
    val process = ProcessBuilder(listOf(file.toString()) + args).directory(git.root.toFile()).redirectErrorStream(true).start()
    process.outputStream.close()
    process.inputStream.readAllBytes()
    return process.waitFor()
  }
}

class HotfixStart(private val git: FlowGit, private val config: FlowConfig) {
  private val branches = Branches(git, config)

  /**
   * Makes the branch of the hotfix [version] on the production branch. With a [plan], the branch gets its commits.
   * The finish writes the [task] into the merge message. The result is false when the user did not solve a conflict.
   */
  fun start(version: String, task: String, push: Boolean, plan: ChangePlan?, resolver: ConflictResolver): Boolean {
    val branch = config.hotfixBranch(version)
    if (!isValidBranch(branch)) throw FlowException(GitflowBundle.message("error.version", version))
    branches.fetch()
    branches.update(config.production)
    if (git.commit("refs/heads/$branch") != null || branches.hasRemoteBranch(branch)) throw FlowException(GitflowBundle.message("error.branch.exists", branch))
    val tag = config.tag(version)
    if (git.commit("refs/tags/$tag") != null) throw FlowException(GitflowBundle.message("error.tag.exists", tag))
    val hooks = Hooks(git, config)
    val args = arrayOf(tag, config.origin, branch, config.production)
    hooks.before("start", *args)
    if (plan == null) {
      git.text("checkout", "--no-track", "-b", branch, "refs/heads/${config.production}")
    }
    else if (!plan.apply("refs/heads/${config.production}", branch, resolver)) {
      return false
    }
    git.text("config", "--local", "gitflow.branch.$branch.base", config.production)
    if (task.isNotBlank()) git.text("config", "--local", "gitflow.branch.$branch.$TASK", task.trim())
    hooks.after("start", *args)
    if (push) git.text("push", "--set-upstream", config.origin, "refs/heads/$branch:refs/heads/$branch")
    return true
  }

  companion object {
    const val TASK: String = "task"

    /** The rules of `git check-ref-format`. */
    fun isValidBranch(name: String): Boolean =
      name.isNotEmpty() && !name.startsWith('-') && !name.endsWith('.') && name.none { it <= ' ' || it == '\u007f' || it in "~^:?*[\\" } &&
      ".." !in name && "@{" !in name && name.split('/').none { it.isEmpty() || it.startsWith('.') || it.endsWith(".lock") }
  }
}

/** What a finish meets. The dialog shows it before the first change. */
class FinishPreview(val branch: String, val version: String, val commits: List<FlowCommit>, val isDirty: Boolean, val conflicts: Map<String, List<String>>)

class HotfixFinish(private val git: FlowGit, private val config: FlowConfig, val branch: String) {
  private val branches = Branches(git, config)
  private val version = config.hotfixVersion(branch) ?: throw FlowException(GitflowBundle.message("error.no.hotfix", branch))
  private val tag = config.tag(version)

  /** Fetches, updates the branches and tries the merges without the working folder. */
  fun preview(): FinishPreview {
    branches.fetch()
    val targets = listOfNotNull(config.production, config.develop)
    (targets + branch).forEach(branches::update)
    val tip = git.commit("refs/heads/$branch") ?: throw FlowException(GitflowBundle.message("error.branch", branch))
    val conflicts = LinkedHashMap<String, List<String>>()
    var source = tip
    for (target in targets) {
      val ours = git.commit("refs/heads/$target")!!
      if (git.isAncestor(source, ours)) {
        if (target == config.production) source = ours
        continue
      }
      val merge = Merges.tree(git, ours, source)
      if (merge.conflicts.isNotEmpty()) conflicts[target] = merge.conflicts
      // The develop branch gets the production branch after the merge.
      source = git.text("commit-tree", merge.hash, "-p", ours, "-p", source, "-m", "preview")
    }
    val commits = git.raw("log", "--format=%H%x1f%P%x1f%an%x1f%at%x1f%s", "refs/heads/${config.production}..refs/heads/$branch").lines().mapNotNull { line ->
      line.split('\u001f').takeIf { it.size == 5 }?.let { FlowCommit(it[0], it[1].split(' '), it[2], java.time.Instant.ofEpochSecond(it[3].toLong()), it[4], "") }
    }
    val isDirty = git.text("status", "--porcelain", "--untracked-files=no").isNotEmpty()
    return FinishPreview(branch, version, commits, isDirty, conflicts)
  }

  /**
   * Merges the hotfix into the production branch, makes the tag and merges the tag into the develop branch, as git-flow
   * does. Each step looks at the repository first, so a second call goes on after a step that failed.
   */
  fun finish(push: Boolean, resolver: ConflictResolver): Boolean {
    git.requireClean()
    val tip = git.commit("refs/heads/$branch") ?: throw FlowException(GitflowBundle.message("error.branch", branch))
    val production = "refs/heads/${config.production}"
    if (tip in git.text("rev-list", "--first-parent", "--max-count=${History.LIMIT}", production).lines()) throw FlowException(GitflowBundle.message("error.no.commits", branch))
    val tagged = git.commit("refs/tags/$tag")
    if (tagged != null && !(git.isAncestor(tip, tagged) && git.isAncestor(tagged, production))) throw FlowException(GitflowBundle.message("error.tag.exists", tag))

    val hooks = Hooks(git, config)
    val args = arrayOf(tag, config.origin, branch)
    hooks.before("finish", *args)
    if (!git.isAncestor(tip, production)) {
      val task = git.run("config", "--get", "gitflow.branch.$branch.${HotfixStart.TASK}").out.trim()
      val message = listOfNotNull("Merge branch '$branch'", task.ifEmpty { null }?.let { "Task: $it" })
      if (!merge(config.production, branch, message, resolver)) return false
    }
    if (tagged == null) git.text("tag", "-a", tag, "-m", tag, production)
    val develop = config.develop
    if (develop != null && !git.isAncestor("refs/tags/$tag", "refs/heads/$develop")) {
      if (!merge(develop, "refs/tags/$tag", listOf("Merge tag '$tag' into $develop"), resolver)) return false
    }
    hooks.after("finish", *args)
    if (push) {
      val refs = listOfNotNull(production, develop?.let { "refs/heads/$it" }, "refs/tags/$tag")
      // All or nothing: a rejected branch must not leave a tag without its commit on the server.
      git.text("push", "--atomic", config.origin, *refs.map { "$it:$it" }.toTypedArray())
    }
    val last = develop ?: config.production
    if (git.currentBranch() != last) git.text("checkout", last)
    if (push && branches.hasRemoteBranch(branch)) git.run("push", config.origin, "--delete", "refs/heads/$branch")
    // The check above is stronger than the one of "branch -d": the production branch has all the commits.
    git.text("branch", "-D", branch)
    git.run("config", "--local", "--remove-section", "gitflow.branch.$branch")
    return true
  }

  private fun merge(target: String, source: String, message: List<String>, resolver: ConflictResolver): Boolean {
    val before = git.currentBranch()
    if (before != target) git.text("checkout", target)
    val output = git.run("merge", "--no-ff", "--no-edit", *message.flatMap { listOf("-m", it) }.toTypedArray(), source)
    if (output.exitCode == 0) return true
    if (git.text("ls-files", "--unmerged").isNotEmpty()) {
      if (resolver.resolve(target, source.removePrefix("refs/tags/")) && git.text("ls-files", "--unmerged").isEmpty()) {
        // The merge dialog can make the commit itself.
        if (Files.exists(mergeHead())) git.text("commit", "--no-edit")
        return true
      }
      git.run("merge", "--abort")
      git.run("checkout", branch)
      return false
    }
    git.run("merge", "--abort")
    git.run("checkout", branch)
    throw FlowException(output.error.trim().ifEmpty { output.out.trim() })
  }

  private fun mergeHead(): Path = git.root.resolve(git.text("rev-parse", "--git-path", "MERGE_HEAD"))
}
