package dev.restudio.gitflow

/**
 * The branches of a repository. The names come from the `gitflow.*` settings of git-flow (AVH edition), so a colleague
 * can use the command line tool in the same repository. Without the settings, the names come from the usual branches.
 *
 * [develop] is null in a repository without such a branch. A finish then changes only the [production] branch.
 */
data class FlowConfig(
  val production: String,
  val develop: String?,
  val hotfixPrefix: String,
  val tagPrefix: String,
  val origin: String,
  val hooks: String?,
) {
  fun hotfixBranch(version: String): String = hotfixPrefix + version
  fun tag(version: String): String = tagPrefix + version

  /** The version in the name of a hotfix [branch], or null for another branch. */
  fun hotfixVersion(branch: String): String? = branch.takeIf { it.startsWith(hotfixPrefix) }?.removePrefix(hotfixPrefix)?.ifEmpty { null }

  companion object {
    /** Null when the repository has no production branch, for example before the first commit. */
    fun load(git: FlowGit): FlowConfig? {
      val settings = git.run("config", "--get-regexp", "^gitflow\\.").lines.associate { it.substringBefore(' ') to it.substringAfter(' ', "") }
      val origin = settings["gitflow.origin"]?.ifEmpty { null } ?: "origin"
      fun exists(branch: String) = git.commit("refs/heads/$branch") != null || git.commit("refs/remotes/$origin/$branch") != null
      val configured = settings["gitflow.branch.master"]?.ifEmpty { null }
      val production = configured ?: remoteHead(git, origin)?.takeIf { it in PRODUCTION } ?: PRODUCTION.firstOrNull(::exists) ?: return null
      if (!exists(production)) return null
      val develop = if (configured != null) settings["gitflow.branch.develop"]?.ifEmpty { null } else DEVELOP.firstOrNull(::exists)
      return FlowConfig(
        production,
        develop?.takeIf { it != production && exists(it) },
        settings["gitflow.prefix.hotfix"]?.ifEmpty { null } ?: "hotfix/",
        settings["gitflow.prefix.versiontag"].orEmpty(),
        origin,
        settings["gitflow.path.hooks"]?.ifEmpty { null },
      )
    }

    private fun remoteHead(git: FlowGit, origin: String): String? =
      git.run("rev-parse", "--abbrev-ref", "--verify", "--quiet", "refs/remotes/$origin/HEAD").out.trim().removePrefix("$origin/").ifEmpty { null }

    private val PRODUCTION = listOf("main", "master")
    private val DEVELOP = listOf("develop", "dev")
  }
}
