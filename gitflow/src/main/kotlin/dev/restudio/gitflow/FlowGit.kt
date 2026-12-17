package dev.restudio.gitflow

import java.nio.file.Path
import java.time.Instant

/** The result of a Git command. */
class GitOutput(val exitCode: Int, val out: String, val error: String) {
  val lines: List<String> get() = out.lines().filter { it.isNotEmpty() }
}

/** An error that the user can read. */
class FlowException(message: String) : Exception(message)

/** Runs the Git commands in one repository. The calls block, so do not use them on the EDT. */
interface FlowGit {
  val root: Path

  /** The Git folder of the repository, for the hooks. */
  val gitDir: Path

  fun run(command: String, vararg args: String): GitOutput

  /** The output of a command that must succeed, without the spaces around it. */
  fun text(command: String, vararg args: String): String = raw(command, *args).trim()

  /** As [text], but with all the characters. The field separators of a log count as spaces, so a trim removes them. */
  fun raw(command: String, vararg args: String): String {
    val output = run(command, *args)
    if (output.exitCode != 0) {
      throw FlowException(output.error.trim().ifEmpty { output.out.trim() }.ifEmpty { "git $command: ${output.exitCode}" })
    }
    return output.out
  }

  fun succeeds(command: String, vararg args: String): Boolean = run(command, *args).exitCode == 0

  /** The commit of [ref], or null when it does not exist. */
  fun commit(ref: String): String? =
    run("rev-parse", "--verify", "--quiet", "$ref^{commit}").takeIf { it.exitCode == 0 }?.out?.trim()?.ifEmpty { null }

  /** The commits of [range], the newest one first. */
  fun log(range: String, vararg options: String): List<FlowCommit> = raw("log", "--format=%H%x1f%P%x1f%an%x1f%at%x1f%s", *options, range).lines().mapNotNull { line ->
    line.split('\u001f').takeIf { it.size == 5 }?.let { FlowCommit(it[0], it[1].split(' '), it[2], Instant.ofEpochSecond(it[3].toLong()), it[4], "") }
  }

  fun isAncestor(ancestor: String, of: String): Boolean = succeeds("merge-base", "--is-ancestor", ancestor, of)

  /** The current branch, or null for a detached HEAD. */
  fun currentBranch(): String? = run("branch", "--show-current").out.trim().ifEmpty { null }

  fun requireClean() {
    if (text("status", "--porcelain", "--untracked-files=no").isNotEmpty()) throw FlowException(GitflowBundle.message("error.dirty"))
  }
}

/** Asks the user to solve the conflicts in the working folder. */
fun interface ConflictResolver {
  /**
   * [ours] and [theirs] name the two sides for the user. For example the branch "main" and the hotfix.
   * The result is false when the user stops.
   */
  fun resolve(ours: String, theirs: String): Boolean
}
