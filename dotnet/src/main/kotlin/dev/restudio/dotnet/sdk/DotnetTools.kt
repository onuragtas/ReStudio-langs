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
  private const val NETCOREDBG_VERSION = "3.2.0-1092-restudio.1"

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
   * The netcoredbg of Samsung with the patches in `tools/netcoredbg`, so that the Evaluate window can change each variable.
   * Samsung has no build for macOS on Intel.
   */
  val NETCOREDBG_DOWNLOADS: Map<Platform, InstallRecipe.Download> = mapOf(
    Platform.MAC_ARM64 to netcoredbg("osx-arm64.zip", "06687888e96237608c6459ceac10cf168faf0c9d866fddd1453199918c7e50ee"),
    Platform.LINUX_ARM64 to netcoredbg("linux-arm64.tar.gz", "5a0edc24e7832a36e9e2c6be35879e099b4760243ffe44fb1c4cb2a318aad586"),
    Platform.LINUX_X64 to netcoredbg("linux-amd64.tar.gz", "d05834e25a6b3705a106f5b11472d38ac4c2f051d9971b37b09d08c2e7cf2a3d"),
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
