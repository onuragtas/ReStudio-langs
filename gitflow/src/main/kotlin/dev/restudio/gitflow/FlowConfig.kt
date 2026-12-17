package dev.restudio.gitflow

/** The kinds of branches of git-flow. The [id] is the name in its settings and its hooks. */
enum class BranchKind(val id: String) {
  FEATURE("feature"), BUGFIX("bugfix"), RELEASE("release"), HOTFIX("hotfix"), SUPPORT("support");

  /** The name of such a branch is a version, and its finish makes the tag. */
  val isVersion: Boolean get() = this == RELEASE || this == HOTFIX
}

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
  /** The start of the branch names. The hotfix has [hotfixPrefix]. */
  val prefixes: Map<BranchKind, String> = DEFAULT_PREFIXES,
  /** The branches of the test servers, for example `test` and `stage`. The work goes there before its version. */
  val environments: List<String> = emptyList(),
) {
  fun prefix(kind: BranchKind): String = if (kind == BranchKind.HOTFIX) hotfixPrefix else prefixes[kind] ?: DEFAULT_PREFIXES.getValue(kind)

  fun branch(kind: BranchKind, name: String): String = prefix(kind) + name

  /** The kind of [branch] and the name after its prefix, or null for another branch. */
  fun kind(branch: String): Pair<BranchKind, String>? =
    BranchKind.entries.firstOrNull { branch.startsWith(prefix(it)) && branch.length > prefix(it).length }?.let { it to branch.removePrefix(prefix(it)) }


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
      val usedDevelop = develop?.takeIf { it != production && exists(it) }
      val environments = settings[ENVIRONMENTS]?.split(' ', ',')?.filter { it.isNotEmpty() } ?: USUAL_ENVIRONMENTS
      return FlowConfig(
        production,
        usedDevelop,
        settings["gitflow.prefix.hotfix"]?.ifEmpty { null } ?: "hotfix/",
        settings["gitflow.prefix.versiontag"].orEmpty(),
        origin,
        settings["gitflow.path.hooks"]?.ifEmpty { null },
        DEFAULT_PREFIXES.mapValues { (kind, prefix) -> settings["gitflow.prefix.${kind.id}"]?.ifEmpty { null } ?: prefix },
        environments.distinct().filter { it != production && it != usedDevelop && exists(it) },
      )
    }

    private fun remoteHead(git: FlowGit, origin: String): String? =
      git.run("rev-parse", "--abbrev-ref", "--verify", "--quiet", "refs/remotes/$origin/HEAD").out.trim().removePrefix("$origin/").ifEmpty { null }

    /** The setting with the names of the environment branches. It is our own: git-flow has none. */
    const val ENVIRONMENTS: String = "gitflow.branch.environments"

    private val DEFAULT_PREFIXES = BranchKind.entries.filter { it != BranchKind.HOTFIX }.associateWith { "${it.id}/" }
    private val USUAL_ENVIRONMENTS = listOf("test", "testing", "qa", "stage", "staging", "uat", "preprod")
    private val PRODUCTION = listOf("main", "master")
    private val DEVELOP = listOf("develop", "dev")
  }
}
