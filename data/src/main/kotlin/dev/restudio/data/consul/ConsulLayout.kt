package dev.restudio.data.consul

import dev.restudio.data.discover.EnvironmentWords

/**
 * The place of a configuration file in Consul, usually `team/project/environment/path/to/file`. The part after the
 * environment is the path of the file in the project. [project] is the part before the environment.
 */
data class ConsulFile(val project: String, val environment: String, val path: String)

/** Reads the environments of the projects from the keys of Consul. */
object ConsulLayout {
  /** The file of [key], or null for a key with another layout or with a path that is not safe. */
  fun parse(key: String): ConsulFile? {
    val parts = key.split('/')
    if (parts.any { it.isEmpty() }) return null
    // The folder with the name of an environment, for example "test". The usual place wins, also with an unknown name.
    val index = ENVIRONMENT_PLACES.firstOrNull { it < parts.lastIndex && EnvironmentWords.isName(parts[it]) } ?: ENVIRONMENT_PLACES.first()
    if (index >= parts.lastIndex) return null
    val path = parts.drop(index + 1)
    return ConsulFile(parts.take(index).joinToString("/"), parts[index], path.joinToString("/")).takeIf { isSafe(path) }
  }

  /** `team/project/environment`, then `project/environment`, then `company/team/project/environment`. */
  private val ENVIRONMENT_PLACES = listOf(2, 1, 3)

  /** The key prefix of the files of [environment] of [project]. */
  fun prefix(project: String, environment: String): String = "$project/$environment/"

  /** A key must not write outside of the target folder, and not into the Git folder: Git runs the hooks in it. */
  private fun isSafe(path: List<String>): Boolean =
    path.none { it == "." || it == ".." || it.equals(".git", ignoreCase = true) || it.any { c -> c == '\\' || c == ':' || c.code < 32 } }

  /** The project whose name is one of [names], for example the name of the project folder. Null when it is not clear. */
  fun guess(projects: Collection<String>, names: Collection<String>): String? {
    val wanted = names.mapTo(HashSet(), ::normal)
    return projects.filter { normal(it.substringAfterLast('/')) in wanted }.singleOrNull()
  }

  private fun normal(name: String): String = name.lowercase().filter { it.isLetterOrDigit() }

  /**
   * The folder for the files [paths]. [existing] has the files of the project with the same names. Usually the folder is
   * [base]. When the files are all in another folder, for example in `src/Api`, the folder with the most files wins.
   */
  fun targetFolder(base: String, paths: Collection<String>, existing: Collection<String>): String {
    val votes = paths.flatMap { path -> existing.filter { it.endsWith("/$path") }.map { it.removeSuffix("/$path") } }
      .filter { it == base || it.startsWith("$base/") && it.removePrefix(base).split('/').none(BUILD_FOLDERS::contains) }
      .groupingBy { it }.eachCount()
    val most = votes.values.maxOrNull() ?: return base
    val best = votes.filterValues { it == most }.keys
    return if (base in best) base else best.singleOrNull() ?: base
  }

  /** These folders can have copies of the configuration files. */
  private val BUILD_FOLDERS = setOf("bin", "obj", "build", "dist", "out", "target", "node_modules", "vendor")
}
