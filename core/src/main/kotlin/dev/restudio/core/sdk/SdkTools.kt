package dev.restudio.core.sdk

import dev.restudio.core.CoreBundle
import dev.restudio.core.sdk.install.InstallRecipe
import dev.restudio.core.sdk.install.ToolInstaller
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries

/**
 * The SDK tools that more than one language plugin needs: `go`, `dotnet`, `php`, `node`, `npm` and `flutter`.
 *
 * When this computer has no Go, .NET SDK or Node.js, the IDE installs the pinned version from the official archive.
 * Each [Platform] has its own archive and checksum. The vendors publish the checksums.
 */
object SdkTools {
  private val home: Path = Path.of(System.getProperty("user.home"))

  private const val GO_VERSION = "1.27.5"
  private const val DOTNET_VERSION = "10.0.405"
  private const val NODE_VERSION = "26.15.0"

  /**
   * The lowest .NET SDK major version that the IDE uses.
   *
   * Roslyn LS 5.x is a tool package with runtime-specific packages (`DotNetCliTool Version="2"`). An older SDK stops
   * with "uses unsupported runner ''", and the server needs the .NET 10 runtime.
   */
  const val MIN_DOTNET_SDK: Int = 10

  /** The Go archives from go.dev. The archive has the `go` directory. */
  val GO_DOWNLOADS: Map<Platform, InstallRecipe.Download> = mapOf(
    Platform.MAC_ARM64 to go("darwin-arm64", "fc3e42ad253316ca380b8c79650e5949a2070035240bcba14020400eef19d2b0"),
    Platform.MAC_X64 to go("darwin-amd64", "830cfc7aa9cac957f03908131bee2a0e0e5d5b22f1596e2b5dcdd8740e1ee597"),
    Platform.LINUX_ARM64 to go("linux-arm64", "6646f0fca41f88090aef3ebbfc2b93a80b33c329f16f8a140302809eea0ebbdb"),
    Platform.LINUX_X64 to go("linux-amd64", "174b28eaedab04ef98bf14ee72d24122d14f66fcde618c76028b61d9f88fff91"),
  )

  /** The .NET SDK archives from Microsoft, with the SHA-512 from the release metadata. The archive has `dotnet` at the root. */
  val DOTNET_DOWNLOADS: Map<Platform, InstallRecipe.Download> = mapOf(
    Platform.MAC_ARM64 to dotnet(
      "osx-arm64",
      "4930fde3d05c805ea811953d18fdad639dc5b06d865a24a5cbfa19552ec136b5cd30795d73c9cac5df4ec7e3f8c9236df154d2edb3ee3adbee0156f674cf4543",
    ),
    Platform.MAC_X64 to dotnet(
      "osx-x64",
      "7bfabbb3225bf94932bbc22e2bd736b4198c4411845de25e0f20c890acc018d3748932e243110a378d328e4fef46869e484d74078b180fbf596f5ded22db77e5",
    ),
    Platform.LINUX_ARM64 to dotnet(
      "linux-arm64",
      "edd11c67120c01ca567547f5eaf018fbff6dad7f3bf09b2528b81f4e52c99aec931be3a486552578b988937ef3fabf7a097e9d9fdc91473c79503ae3cee8d7bb",
    ),
    Platform.LINUX_X64 to dotnet(
      "linux-x64",
      "04194d97c08e371b9a91fa0617ad23dc6b228d3f7c776201c01af1433d569f95f3f30c88c6617c3bbc70f54eb8b4c4333a8b02bdb3ec80fb684dce54e2a37da5",
    ),
  )

  /** The Node.js archives from nodejs.org. The archive has the `node-v<version>-<platform>` directory. */
  val NODE_DOWNLOADS: Map<Platform, InstallRecipe.Download> = mapOf(
    Platform.MAC_ARM64 to node("darwin-arm64", "6de622de10ad1bd66a25d6d5d9cef09aafc9b9985a79e83dfa0d52f0c93be406"),
    Platform.MAC_X64 to node("darwin-x64", "4cb7bb2d4757f21159359588d340a77df31c6055af4948e0891de910474f7f06"),
    Platform.LINUX_ARM64 to node("linux-arm64", "7fee839b2ac4e5f1ed4cf56c2e484b317e9ca8e06b7829fa10ba465a98251e67"),
    Platform.LINUX_X64 to node("linux-x64", "a531f5c08156828506cb0db029ef0ed4c4411482a2961763bcb1408ff2dbc0c0"),
  )

  val GO: Tool = Tool(
    "go",
    CoreBundle.message("tool.go"),
    fallbacks = { listOf(Path.of("/usr/local/go/bin/go")) },
    recipe = InstallRecipe.forCurrentPlatform(GO_DOWNLOADS),
  )

  val DOTNET: Tool = Tool(
    "dotnet",
    CoreBundle.message("tool.dotnet"),
    preferred = { listOfNotNull(System.getenv("DOTNET_ROOT")?.let { Path.of(it, "dotnet") }) },
    fallbacks = { listOf(home.resolve(".dotnet/dotnet"), Path.of("/usr/local/share/dotnet/dotnet")) },
    recipe = InstallRecipe.forCurrentPlatform(DOTNET_DOWNLOADS),
    accepts = { hasDotnetSdk(it, MIN_DOTNET_SDK) },
  )

  val PHP: Tool = Tool("php", CoreBundle.message("tool.php"))

  val NODE: Tool = Tool("node", CoreBundle.message("tool.node"), recipe = InstallRecipe.forCurrentPlatform(NODE_DOWNLOADS))

  /** npm comes in the Node.js archive. The managed `npm` is a link next to the managed `node`. */
  val NPM: Tool = Tool(
    "npm",
    CoreBundle.message("tool.npm"),
    fallbacks = { listOfNotNull(NODE.recipe?.let { ToolInstaller.installedPath(NODE, it) }?.resolveSibling("npm")) },
    providedBy = NODE,
  )

  /**
   * The `flutter` command. `FLUTTER_ROOT` wins over the PATH.
   * After the PATH, it tries `~/flutter`, `~/development/flutter` and the Homebrew cask.
   */
  val FLUTTER: Tool = Tool(
    "flutter",
    CoreBundle.message("tool.flutter"),
    preferred = { listOfNotNull(System.getenv("FLUTTER_ROOT")?.takeIf { it.isNotBlank() }?.let { Path.of(it, "bin", "flutter") }) },
    fallbacks = {
      listOf(home.resolve("flutter/bin/flutter"), home.resolve("development/flutter/bin/flutter")) +
        homebrewCasks("flutter").map { it.resolve("flutter/bin/flutter") }
    },
  )

  val ALL: List<Tool> = listOf(GO, DOTNET, PHP, NODE, NPM, FLUTTER)

  /**
   * Returns the root directory of the Flutter SDK, or `null`.
   *
   * The `flutter` command can be a symbolic link, for example in `/opt/homebrew/bin`. Thus the function follows the link.
   */
  fun flutterSdkRoot(): Path? {
    val flutter = ToolLocator.find(FLUTTER) ?: return null
    val real = runCatching { flutter.toRealPath() }.getOrDefault(flutter)
    return real.parent?.parent?.takeIf { Files.isDirectory(it.resolve("packages")) || Files.isDirectory(it.resolve("bin/cache")) }
  }

  /**
   * Returns `true` when the `dotnet` command [dotnet] has an SDK with the major version [minMajor] or higher.
   *
   * The function reads the `sdk` directory and starts no process. It follows a symbolic link. For the Homebrew
   * script `bin/dotnet`, it also reads `libexec/sdk`.
   */
  fun hasDotnetSdk(dotnet: Path, minMajor: Int): Boolean {
    val real = runCatching { dotnet.toRealPath() }.getOrDefault(dotnet)
    val roots = listOfNotNull(real.parent, real.parent?.parent?.resolve("libexec"))
    return roots.asSequence()
      .map { it.resolve("sdk") }
      .filter { it.isDirectory() }
      .flatMap { it.listDirectoryEntries().asSequence() }
      .mapNotNull { it.fileName.toString().substringBefore('.').toIntOrNull() }
      .any { it >= minMajor }
  }

  private fun go(name: String, checksum: String) = InstallRecipe.Download(
    url = "https://go.dev/dl/go$GO_VERSION.$name.tar.gz",
    checksum = checksum,
    version = GO_VERSION,
    executable = "go/bin/go",
    archive = InstallRecipe.Archive.TAR,
  )

  private fun dotnet(rid: String, checksum: String) = InstallRecipe.Download(
    url = "https://builds.dotnet.microsoft.com/dotnet/Sdk/$DOTNET_VERSION/dotnet-sdk-$DOTNET_VERSION-$rid.tar.gz",
    checksum = checksum,
    version = DOTNET_VERSION,
    executable = "dotnet",
    archive = InstallRecipe.Archive.TAR,
  )

  private fun node(name: String, checksum: String) = InstallRecipe.Download(
    url = "https://nodejs.org/dist/v$NODE_VERSION/node-v$NODE_VERSION-$name.tar.gz",
    checksum = checksum,
    version = NODE_VERSION,
    executable = "node-v$NODE_VERSION-$name/bin/node",
    archive = InstallRecipe.Archive.TAR,
  )

  private fun homebrewCasks(name: String): List<Path> =
    listOf(Path.of("/opt/homebrew/Caskroom", name), Path.of("/usr/local/Caskroom", name))
      .filter { it.isDirectory() }
      .flatMap { it.listDirectoryEntries() }
      .filter { it.isDirectory() }
}

/** Registers [SdkTools] on the ReStudio Tools settings page. */
class SdkToolProvider : ToolProvider {
  override fun tools(): List<Tool> = SdkTools.ALL
}
