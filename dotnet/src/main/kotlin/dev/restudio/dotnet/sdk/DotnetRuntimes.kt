package dev.restudio.dotnet.sdk

import com.google.gson.JsonParser
import com.intellij.execution.ExecutionException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import dev.restudio.core.sdk.Platform
import dev.restudio.core.sdk.SdkTools
import dev.restudio.core.sdk.Tool
import dev.restudio.core.sdk.install.InstallRecipe
import dev.restudio.core.sdk.install.ToolInstaller
import dev.restudio.dotnet.DotnetBundle
import dev.restudio.dotnet.project.DotnetProject
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * The .NET runtime that a project needs to run, and its install.
 *
 * The SDK and the runtime are different. The IDE uses only an SDK of version 10 or higher ([SdkTools.DOTNET]).
 * This SDK builds a `net8.0` or `net9.0` project, but the app needs the 8.0 or 9.0 runtime to run. The host stops with
 * "You must install or update .NET to run this application" when the `DOTNET_ROOT` has no such runtime.
 *
 * When the selected dotnet has the runtime, the app uses it. Else the IDE installs the pinned ASP.NET Core runtime
 * of the channel (it also contains `Microsoft.NETCore.App`) into its own directory. Then it links the frameworks into
 * the `shared` directory of the managed SDK, and the app uses the managed SDK. The IDE does not change a dotnet that
 * the user installed.
 */
object DotnetRuntimes {
  const val NETCORE: String = "Microsoft.NETCore.App"
  const val ASPNETCORE: String = "Microsoft.AspNetCore.App"

  private val LOG = logger<DotnetRuntimes>()

  /** The runtime that a project needs: the channel, for example `9.0`, and if it needs ASP.NET Core. */
  data class Need(val channel: String, val aspNetCore: Boolean) {
    val frameworks: List<String> get() = if (aspNetCore) listOf(NETCORE, ASPNETCORE) else listOf(NETCORE)
  }

  /**
   * The ASP.NET Core runtime archives of Microsoft, with the SHA-512 from the release metadata
   * (`builds.dotnet.microsoft.com/dotnet/release-metadata/<channel>/releases.json`). The 10.0 runtime comes with the SDK.
   */
  val DOWNLOADS: Map<String, Map<Platform, InstallRecipe.Download>> = mapOf(
    "8.0" to channel(
      "8.0.34",
      Platform.MAC_ARM64 to "1000c26c9be655e124678569e53982c84175949caf73da3514b23ed5fd39fe8fd0667d40124c650b6b97698c264bd34c8450055f734fba280f0fb943b4173a09",
      Platform.MAC_X64 to "2f7d6e0fa6fbb1d2db7808a9d98434daf089fec6546ce6ddea8c7cb9dacec15916469cf335213f24ec9062a61c5d43361d49e020631fd5e1e3212d8def80faa6",
      Platform.LINUX_ARM64 to "347c0bf1e5c1e500c15a7e45bddd2f7a54aea1965b0aae187a5f0f21483e365d8dcadd1c6166916bcc88561ef59a808b09e0c0e8ca894e6f946df0ba668fb92e",
      Platform.LINUX_X64 to "ecf5b14d8a7ec32a3662f131e74c40f9003534e98b24c682c07c0d68f653d08fb1d67c9b3497efdd3d2790179cbeda9fc80b1f88736964411719d94feada9533",
    ),
    "9.0" to channel(
      "9.0.23",
      Platform.MAC_ARM64 to "665eb4f9aee59298f0f22852d878cc3afe28b9bdf5c03fd3fafde7cde654a55d0c3e0262fd12b58e1d04d6ea514e8b2321909570407e465f47de077e84f09afd",
      Platform.MAC_X64 to "2f9f9600e5beeac71d6101a9a0c208f5d964316de32e4d15366bc613c985d558f0b4e1121c3c4b3bbc36e3637cff3546dc97c81bf00dc40cb9e02ca3f3b983ca",
      Platform.LINUX_ARM64 to "eda0d6a5c58019f83284f428b2c0d15c7689fb141c452f58f30adcb04366ebe499a5996000c6cd1f7b4979989e8e2671eddcac0a90d86323a62848dd6c681b0b",
      Platform.LINUX_X64 to "d4f5d2e3c7296c3736817dbd39b4942a8a8ab2137032856389f533e93c94275b11e206b580f3d2e27dfa2dabf96a5ec7eb9dba9120f97a1285e6df543874b21b",
    ),
  )

  /** One install tool for each channel, for example `dotnet-runtime-9.0`. */
  val TOOLS: Map<String, Tool> = DOWNLOADS.mapValues { (channel, downloads) ->
    Tool(
      "dotnet-runtime-$channel",
      DotnetBundle.message("tool.dotnet.runtime", channel),
      recipe = InstallRecipe.forCurrentPlatform(downloads),
    )
  }

  /**
   * Returns the runtime channel of a target framework moniker, for example `9.0` for `net9.0` and `net9.0-windows`.
   * Returns `null` for .NET Framework (`net48`), .NET Standard, .NET Core 3.x and earlier.
   */
  fun channel(targetFramework: String): String? {
    val match = Regex("^net(\\d+)\\.(\\d+)(-.*)?$").find(targetFramework.trim().lowercase()) ?: return null
    val major = match.groupValues[1].toInt()
    if (major < 5) return null
    return "$major.${match.groupValues[2]}"
  }

  /**
   * The runtime that [project] needs for its Debug build, or `null` when the IDE cannot tell.
   *
   * The `runtimeconfig.json` of the build output decides when it exists. Else the target framework and the Web SDK decide.
   */
  fun need(project: DotnetProject): Need? {
    project.targetPath?.let(::runtimeConfig)?.let { return it }
    val channel = project.targetFramework?.let(::channel) ?: return null
    return Need(channel, project.sdk == WEB_SDK)
  }

  /** Reads the frameworks of `<assembly>.runtimeconfig.json` next to [assembly]. */
  fun runtimeConfig(assembly: Path): Need? {
    val file = assembly.resolveSibling(assembly.fileName.toString().removeSuffix(".dll") + ".runtimeconfig.json")
    if (!Files.isRegularFile(file)) return null
    val options = runCatching { JsonParser.parseString(Files.readString(file)).asJsonObject["runtimeOptions"]?.asJsonObject }.getOrNull() ?: return null
    val frameworks = buildList {
      options["framework"]?.takeIf { it.isJsonObject }?.let { add(it.asJsonObject) }
      options["frameworks"]?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { if (it.isJsonObject) add(it.asJsonObject) }
    }
    val versions = frameworks.associate { (it["name"]?.asString ?: "") to (it["version"]?.asString ?: "") }
    val channel = versions[NETCORE]?.split('.')?.take(2)?.takeIf { it.size == 2 }?.joinToString(".")
                  ?: versions[ASPNETCORE]?.split('.')?.take(2)?.takeIf { it.size == 2 }?.joinToString(".")
                  ?: return null
    return Need(channel, ASPNETCORE in versions)
  }

  /** `true` when the dotnet in [root] has each framework of [need] in its channel. */
  fun has(root: Path, need: Need): Boolean = need.frameworks.all { hasFramework(root, it, need.channel) }

  private fun hasFramework(root: Path, framework: String, channel: String): Boolean {
    val directory = root.resolve("shared").resolve(framework)
    if (!directory.isDirectory()) return false
    return directory.listDirectoryEntries().any { it.name.startsWith("$channel.") && it.isDirectory() }
  }

  /** The root of the managed .NET SDK, or `null` when it is not installed. */
  fun managedRoot(): Path? = SdkTools.DOTNET.recipe?.let { ToolInstaller.installedPath(SdkTools.DOTNET, it) }?.parent

  /**
   * The dotnet root for the app of [need], without an install: the selected dotnet when it has the runtime,
   * else the managed SDK when it has the runtime, else the selected dotnet.
   */
  fun root(need: Need?): Path? {
    val selected = DotnetSdk.root()
    if (need == null || (selected != null && has(selected, need))) return selected
    return managedRoot()?.takeIf { has(it, need) } ?: selected
  }

  /** `true` when [root] cannot run the app of [need] and the IDE has a pinned runtime for it. */
  fun canInstall(need: Need?): Boolean = need != null && root(need)?.let { has(it, need) } != true && TOOLS[need.channel]?.recipe != null

  /**
   * Makes sure that a dotnet root can run the app of [need], and returns this root. It blocks for the downloads.
   *
   * When the selected dotnet has no runtime for [need], the IDE installs the managed SDK (when it is missing) and the
   * pinned runtime, and it links the runtime into the managed SDK. Call it only in a background thread.
   */
  fun ensure(need: Need?, indicator: ProgressIndicator): Path? {
    root(need)?.let { if (need == null || has(it, need)) return it }
    need ?: return DotnetSdk.root()
    val runtime = TOOLS[need.channel] ?: return DotnetSdk.root()
    val runtimeRecipe = runtime.recipe ?: return DotnetSdk.root()
    val sdkRecipe = SdkTools.DOTNET.recipe ?: return DotnetSdk.root()
    indicator.text = DotnetBundle.message("runtime.install.progress", need.channel)
    val managed = ToolInstaller.installNow(SdkTools.DOTNET, sdkRecipe, indicator).parent
    if (!has(managed, need)) {
      val runtimeRoot = ToolInstaller.installNow(runtime, runtimeRecipe, indicator).parent
      link(runtimeRoot, managed)
    }
    return managed.takeIf { has(it, need) } ?: DotnetSdk.root()
  }

  /**
   * Runs [ensure] in a background task with a progress bar, and stops the current run with a message.
   * Use it where the run cannot wait, for example when the before-run step did not run.
   */
  fun installAndStop(project: Project?, need: Need): Nothing {
    object : Task.Backgroundable(project, DotnetBundle.message("runtime.install.progress", need.channel), true) {
      override fun run(indicator: ProgressIndicator) {
        ensure(need, indicator)
      }
    }.queue()
    throw ExecutionException(DotnetBundle.message("runtime.installing", need.channel))
  }

  /**
   * Links the framework versions of the runtime in [runtimeRoot] into the `shared` directory of [sdkRoot].
   * The runtime archives are made to merge in one root, so the host of the SDK finds them.
   */
  @Synchronized
  fun link(runtimeRoot: Path, sdkRoot: Path) {
    for (framework in listOf(NETCORE, ASPNETCORE)) {
      val source = runtimeRoot.resolve("shared").resolve(framework)
      if (!source.isDirectory()) continue
      val target = Files.createDirectories(sdkRoot.resolve("shared").resolve(framework))
      for (version in source.listDirectoryEntries().filter { it.isDirectory() }) {
        val link = target.resolve(version.name)
        if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) {
          if (Files.isDirectory(link)) continue
          Files.delete(link)
        }
        Files.createSymbolicLink(link, version)
        LOG.info("Linked $framework ${version.name} into $sdkRoot")
      }
    }
  }

  private const val WEB_SDK = "Microsoft.NET.Sdk.Web"

  private fun channel(version: String, vararg checksums: Pair<Platform, String>): Map<Platform, InstallRecipe.Download> =
    checksums.associate { (platform, checksum) ->
      val rid = when (platform) {
        Platform.MAC_ARM64 -> "osx-arm64"
        Platform.MAC_X64 -> "osx-x64"
        Platform.LINUX_ARM64 -> "linux-arm64"
        Platform.LINUX_X64 -> "linux-x64"
      }
      platform to InstallRecipe.Download(
        url = "https://builds.dotnet.microsoft.com/dotnet/aspnetcore/Runtime/$version/aspnetcore-runtime-$version-$rid.tar.gz",
        checksum = checksum,
        version = version,
        executable = "dotnet",
        archive = InstallRecipe.Archive.TAR,
      )
    }
}
