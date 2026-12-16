package dev.restudio.dotnet.sdk

import dev.restudio.core.sdk.Platform
import dev.restudio.core.sdk.Tool
import dev.restudio.core.sdk.ToolProvider
import dev.restudio.core.sdk.install.InstallRecipe
import dev.restudio.dotnet.DotnetBundle

/**
 * The C# language servers and the netcoredbg debugger with their pinned versions.
 *
 * `dotnet tool install` installs the servers on first use. When the .NET SDK is missing, the IDE installs it first.
 * The IDE downloads the netcoredbg release for this platform.
 */
object DotnetTools {
  private const val NETCOREDBG_VERSION = "3.2.0-1092-restudio.3"

  val ROSLYN: Tool = Tool(
    "roslyn-language-server",
    DotnetBundle.message("tool.roslyn"),
    recipe = InstallRecipe.DotnetTool("roslyn-language-server", "5.13.0-1.26514.10", "roslyn-language-server"),
  )

  val CSHARP_LS: Tool = Tool(
    "csharp-ls",
    DotnetBundle.message("tool.csharp.ls"),
    recipe = InstallRecipe.DotnetTool("csharp-ls", "0.28.0", "csharp-ls"),
  )

  /**
   * The netcoredbg of Samsung with the patches in `tools/netcoredbg`, so that the Evaluate window can change each
   * variable, and a step out of an async method stops in its caller.
   * Samsung has no build for macOS on Intel.
   */
  val NETCOREDBG_DOWNLOADS: Map<Platform, InstallRecipe.Download> = mapOf(
    Platform.MAC_ARM64 to netcoredbg("osx-arm64.zip", "6c481e2953bba8dff0af12398b9d8240a773a3b2a55ee8932919d928fea0e267"),
    Platform.LINUX_ARM64 to netcoredbg("linux-arm64.tar.gz", "fed228804223c04f131398651b443525bd250762350fb7817b552eff876e963b"),
    Platform.LINUX_X64 to netcoredbg("linux-amd64.tar.gz", "cbdf59c6c71ae587c1a9b71ea05eb5acf804490c6580dd530e2ada3e9c3d4470"),
  )

  val NETCOREDBG: Tool = Tool(
    "netcoredbg",
    DotnetBundle.message("tool.netcoredbg"),
    recipe = InstallRecipe.forCurrentPlatform(NETCOREDBG_DOWNLOADS),
  )

  private fun netcoredbg(suffix: String, checksum: String) = InstallRecipe.Download(
    url = "https://github.com/onuragtas/ReStudio-langs/releases/download/netcoredbg-$NETCOREDBG_VERSION/netcoredbg-$NETCOREDBG_VERSION-$suffix",
    checksum = checksum,
    version = NETCOREDBG_VERSION,
    executable = "netcoredbg/netcoredbg",
    archive = if (suffix.endsWith(".zip")) InstallRecipe.Archive.ZIP else InstallRecipe.Archive.TAR,
  )
}

/** Registers [DotnetTools] on the settings page ReStudio > Tools. */
class DotnetToolProvider : ToolProvider {
  override fun tools(): List<Tool> = listOf(DotnetTools.ROSLYN, DotnetTools.CSHARP_LS, DotnetTools.NETCOREDBG) + DotnetRuntimes.TOOLS.values
}
