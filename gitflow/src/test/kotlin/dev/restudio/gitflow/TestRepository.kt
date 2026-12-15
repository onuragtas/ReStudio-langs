package dev.restudio.gitflow

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Runs the installed Git without the settings of the user. */
class ProcessGit(override val root: Path) : FlowGit {
  override val gitDir: Path get() = root.resolve(".git")

  override fun run(command: String, vararg args: String): GitOutput {
    val process = ProcessBuilder(listOf("git", "-c", "core.quotepath=false", command) + args).directory(root.toFile()).apply {
      environment() += mapOf(
        "GIT_CONFIG_GLOBAL" to "/dev/null", "GIT_CONFIG_NOSYSTEM" to "1", "GIT_EDITOR" to "true",
        "GIT_AUTHOR_NAME" to "Ada", "GIT_AUTHOR_EMAIL" to "ada@example.com", "GIT_COMMITTER_NAME" to "Ada", "GIT_COMMITTER_EMAIL" to "ada@example.com",
      )
      redirectError(Files.createTempFile("git", ".err").toFile())
    }
    val errors = process.redirectError().file()
    val started = process.start()
    val out = started.inputStream.readAllBytes().decodeToString()
    val exitCode = started.waitFor()
    return GitOutput(exitCode, out, errors.readText()).also { errors.delete() }
  }
}

/** A clone with a bare remote, the branches main and dev, and the version v1.0.1. */
class TestRepository(folder: Path, develop: Boolean = true) {
  val remote: Path = folder.resolve("remote.git").createDirectories()
  val git = ProcessGit(folder.resolve("local").createDirectories())

  init {
    ProcessGit(remote).text("init", "--bare", "-b", "main")
    git.text("init", "-b", "main")
    git.text("remote", "add", "origin", remote.toString())
    commit("base.txt", "base", "Start")
    git.text("tag", "-a", "v1.0.1", "-m", "v1.0.1")
    if (develop) git.text("branch", "dev")
    push()
  }

  val config: FlowConfig get() = FlowConfig.load(git)!!
  val history: History get() = History.load(git, config)

  fun push() {
    git.text("push", "origin", "--all")
    git.text("push", "origin", "--tags")
  }

  fun write(path: String, text: String) {
    git.root.resolve(path).apply { parent.createDirectories() }.writeText(text)
  }

  fun read(path: String): String? = git.root.resolve(path).takeIf { Files.exists(it) }?.readText()

  /** The content of a file in [ref]. */
  fun show(ref: String, path: String): String? = git.run("show", "$ref:$path").takeIf { it.exitCode == 0 }?.out

  fun commit(path: String, text: String, message: String): String {
    write(path, text)
    git.text("add", path)
    git.text("commit", "-m", message)
    return git.text("rev-parse", "HEAD")
  }

  /** Delivers a version with one commit, as a hotfix. */
  fun hotfix(version: String, path: String, text: String, message: String = "Change $path") {
    check(HotfixStart(git, config).start(version, "", false, null, NEVER))
    commit(path, text, message)
    check(HotfixFinish(git, config, "hotfix/$version").finish(true, NEVER))
  }

  /** Merges a branch into main without a version, as the merge button of a server does. */
  fun mergeRequest(branch: String, path: String, text: String) {
    git.text("checkout", "-b", branch, "main")
    commit(path, text, "Work on $path")
    git.text("checkout", "main")
    git.text("merge", "--no-ff", "-m", "Merge branch '$branch' into 'main'", branch)
    git.text("push", "origin", "main")
  }

  companion object {
    val NEVER = ConflictResolver { _, _ -> error("A conflict") }
  }
}
