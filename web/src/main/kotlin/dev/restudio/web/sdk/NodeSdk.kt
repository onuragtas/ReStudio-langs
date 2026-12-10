package dev.restudio.web.sdk

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import dev.restudio.core.lsp.ManagedServers
import dev.restudio.core.sdk.SdkTools
import dev.restudio.core.sdk.Tool
import dev.restudio.core.sdk.ToolLocator
import dev.restudio.core.sdk.install.ToolInstaller
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** Finds Node.js, the package manager of a project and the frontend tools. */
object NodeSdk {
  /** The `node` command. When it is missing, the install starts in the background. */
  fun node(): Path? = ToolInstaller.findOrInstall(null, SdkTools.NODE)

  /** The nearest directory with `package.json` at or above [file]. */
  fun packageRoot(file: VirtualFile): VirtualFile? =
    generateSequence(if (file.isDirectory) file else file.parent) { it.parent }.firstOrNull { it.findChild("package.json") != null }

  /** The package manager of [root], chosen by its lock file. The default is npm. */
  fun packageManager(root: Path): String = when {
    Files.exists(root.resolve("pnpm-lock.yaml")) -> "pnpm"
    Files.exists(root.resolve("yarn.lock")) -> "yarn"
    Files.exists(root.resolve("bun.lockb")) || Files.exists(root.resolve("bun.lock")) -> "bun"
    else -> "npm"
  }

  /** The vscode-js-debug DAP server script. When it is missing, the install starts in the background. */
  fun jsDebugServer(): Path? = ToolInstaller.findOrInstall(null, WebTools.JS_DEBUG)

  /** The `node_modules/.bin` directory of [root]. The package managers install the project tools there. */
  fun binDirectory(root: Path): Path = root.resolve("node_modules/.bin")

  /** Finds [name] first in `node_modules/.bin` of [root], then with [ToolLocator]. */
  fun findTool(name: String, root: Path?): Path? =
    root?.let { binDirectory(it).resolve(name) }?.takeIf { Files.isExecutable(it) } ?: ToolLocator.find(name)

  /** Finds [name] like [findTool]. Returns the bare name when the tool is not installed. */
  fun command(name: String, root: String?): String = findTool(name, root?.let { Path.of(it) })?.toString() ?: name

  /**
   * Returns the command of the language server [tool]: the `node_modules/.bin` of [project] first, then the pinned server.
   * When the server is missing, the install starts, and the server [serverId] starts after the install.
   */
  fun serverCommand(project: Project, tool: Tool, serverId: String): String =
    project.basePath?.let { binDirectory(Path.of(it)).resolve(tool.executable) }?.takeIf { Files.isExecutable(it) }?.toString()
    ?: ManagedServers.require(project, tool, serverId).toString()

  /** The environment of a child process. When [root] is set, `node_modules/.bin` of [root] comes first in the PATH. */
  fun environment(root: Path? = null): Map<String, String> {
    val path = ToolLocator.childPath()
    val bin = root?.let { binDirectory(it) }?.takeIf { Files.isDirectory(it) } ?: return mapOf("PATH" to path)
    return mapOf("PATH" to bin.toString() + File.pathSeparator + path)
  }

  /** The major version of the `typescript` package in `node_modules` of [root], or `null` when it is not installed. */
  fun typeScriptMajorVersion(root: Path): Int? {
    val manifest = root.resolve("node_modules/typescript/package.json")
    if (!Files.isRegularFile(manifest)) return null
    val version = VERSION.find(Files.readString(manifest))?.groupValues?.get(1) ?: return null
    return version.toIntOrNull()
  }

  private val VERSION = Regex(""""version"\s*:\s*"(\d+)\.""")
}
