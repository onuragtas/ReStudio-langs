package dev.restudio.php.analysis

import java.nio.file.Path

/** Makes the PHPStan command lines. The functions have no side effects, so that the tests can call them. */
object PhpStanCommand {
  /** The configuration files that PHPStan reads by itself, in its order. */
  val CONFIGURATIONS: List<String> = listOf("phpstan.neon", "phpstan.neon.dist", "phpstan.dist.neon")

  /** The level when the project has no configuration file. The user can change it in the PHP settings. */
  const val DEFAULT_LEVEL: Int = 5

  /** The highest PHPStan level. */
  const val MAX_LEVEL: Int = 10

  /**
   * The environment variables that make PHPStan 2.3 write a different JSON shape for AI agents.
   * The IDE removes them from the PHPStan environment, for example when a coding agent started the IDE.
   */
  val AGENT_VARIABLES: Set<String> = setOf(
    "AI_AGENT", "CLAUDECODE", "CLAUDE_CODE", "CURSOR_AGENT", "CURSOR_TRACE_ID", "GEMINI_CLI", "CODEX_SANDBOX",
    "CODEX_CI", "AUGMENT_AGENT", "OPENCODE", "OPENCODE_CLIENT", "AMP_AGENT", "GOOSE_TERMINAL", "REPL_ID",
  )

  /**
   * The arguments after the PHPStan command.
   *
   * With a [configuration] file, the level and the paths come from the file. Then [paths] limit the run, for example
   * to the saved files. Without a configuration file, the run uses [level], and [paths] must not be empty.
   */
  fun arguments(configuration: String?, level: Int, paths: List<String>): List<String> =
    listOf("analyse", "--error-format=json", "--no-progress", "--no-interaction", "--memory-limit=$MEMORY_LIMIT") +
      (if (configuration != null) listOf("--configuration=$configuration") else listOf("--level=${level.coerceIn(0, MAX_LEVEL)}")) +
      paths

  /**
   * The command that starts [script] on this computer. PHP runs a PHAR and the Composer proxy in `vendor/bin`.
   * An other script, for example a `phpstan` on the PATH, starts by itself.
   */
  fun hostTool(php: String, script: Path): List<String> {
    val text = script.toString().replace('\\', '/')
    return if (text.endsWith(".phar") || "/vendor/bin/" in text) listOf(php, text) else listOf(text)
  }

  /** The command that starts [script] with the PHP of a running Docker container, in [containerRoot]. */
  fun dockerTool(docker: String, container: String, containerRoot: String, script: String): List<String> =
    listOf(docker, "exec", "-i", "-w", containerRoot, container, "php", script)

  /** The PHAR path in a Docker container. The version is in the name, so that two versions do not mix. */
  fun pharInContainer(version: String): String = "/tmp/restudio-phpstan-$version.phar"

  /** The environment of PHPStan: [base] without [AGENT_VARIABLES], with [extra] on top. */
  fun environment(base: Map<String, String>, extra: Map<String, String>): Map<String, String> =
    base.filterKeys { it !in AGENT_VARIABLES } + extra

  private const val MEMORY_LIMIT = "2G"
}
