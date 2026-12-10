package dev.restudio.dotnet.sdk

import com.intellij.openapi.project.Project
import dev.restudio.core.sdk.SdkTools
import dev.restudio.core.sdk.ToolLocator
import dev.restudio.core.sdk.install.ToolInstaller
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * Finds the .NET host and the tools around it.
 *
 * Homebrew installs `dotnet` as a shell script that starts `libexec/dotnet`. netcoredbg cannot debug through the
 * script: the launch fails with 0x80004005. Thus [host] returns the real host, and [root] its directory.
 */
object DotnetSdk {
  /** The `dotnet` command for build, run and test. */
  fun command(): Path? = ToolLocator.find("dotnet")

  /**
   * Finds the `dotnet` command as [command] does. When it is missing, the .NET SDK install starts in the background
   * and the result is `null`. [project] is the project for the notification.
   */
  fun commandOrInstall(project: Project?): Path? = ToolInstaller.findOrInstall(project, SdkTools.DOTNET)

  /** The real `dotnet` host executable. */
  fun host(): Path? {
    val command = command()?.toRealPath() ?: return null
    val libexecHost = command.parent?.parent?.resolve("libexec/dotnet")
    return if (libexecHost != null && Files.isExecutable(libexecHost)) libexecHost else command
  }

  /** The value for `DOTNET_ROOT`: the directory of the real host. */
  fun root(): Path? = host()?.parent

  /** The `dotnet` host in [root], or the real host of [command] when [root] is `null`. */
  fun host(root: Path?): Path? = root?.resolve("dotnet")?.takeIf { Files.isExecutable(it) } ?: host()

  /**
   * The environment for each .NET child process.
   *
   * The CLI writes its messages in the system language. The plugin reads some of them, so it asks for English.
   * [root] is the dotnet root for the process. The default is the selected dotnet; an app can need another root
   * (see [DotnetRuntimes.root]). The directory of the root comes first in the PATH. Thus a child process, for example the MSBuild
   * search of Roslyn LS, does not find an older SDK on the PATH.
   */
  fun environment(root: Path? = root()): Map<String, String> = buildMap {
    val path = ToolLocator.childPath()
    put("PATH", root?.let { it.toString() + File.pathSeparator + path } ?: path)
    put("DOTNET_CLI_UI_LANGUAGE", "en")
    put("DOTNET_NOLOGO", "1")
    root?.let { put("DOTNET_ROOT", it.toString()) }
  }

  /**
   * Finds netcoredbg as [ToolLocator] does. When the pinned version is missing, the install starts in the background.
   *
   * [project] is the project for the notification. With `null`, the notification goes to the active window.
   */
  fun netcoredbg(project: Project? = null): Path? = ToolInstaller.findOrInstall(project, DotnetTools.NETCOREDBG)

}
