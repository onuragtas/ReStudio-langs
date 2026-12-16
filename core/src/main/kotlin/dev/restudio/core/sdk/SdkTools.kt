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
 * When this computer has no Go, .NET SDK, PHP, Node.js or Flutter SDK, the IDE installs the pinned version from the
 * official archive. Each [Platform] has its own archive and checksum. The vendors publish the checksums.
 * Google gives no Flutter SDK archive for Linux arm64. On that platform the user installs Flutter.
 */
object SdkTools {
  private val home: Path = Path.of(System.getProperty("user.home"))

  private const val GO_VERSION = "1.27.5"
  private const val DOTNET_VERSION = "10.0.405"
  private const val NODE_VERSION = "26.15.0"
  private const val PHP_VERSION = "8.5.8"
  private const val FLUTTER_VERSION = "3.50.2"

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

  /**
   * The static PHP archives of static-php-cli, with the SHA-256 that the project publishes. The archive has `php` at the root.
   *
   * The build has the usual extensions of the `common` set, but not Xdebug.
   */
  val PHP_DOWNLOADS: Map<Platform, InstallRecipe.Download> = mapOf(
    Platform.MAC_ARM64 to php("macos-aarch64", "cba9bd8b38b51ef2c7cebf02af689e4481bbd07f65edc0b63d3a43b04e0c9db7"),
    Platform.MAC_X64 to php("macos-x86_64", "05751000c6643f82e8377ed19d55bc159f84bbed46ace1fcc6f62be9866c787c"),
    Platform.LINUX_ARM64 to php("linux-aarch64", "af995ef6b3187b39932a00714dfb97e44bfa40a9243c4c29f61f19d583950753"),
    Platform.LINUX_X64 to php("linux-x86_64", "517a18e0f0874de35669fe134eb3c52508e128a6d1da5bf890760cb800ada410"),
  )

  /**
   * The stable Flutter SDK archives from Google, with the SHA-256 from `releases_<os>.json`. The archive has the `flutter`
   * directory. Linux arm64 has no archive.
   */
  val FLUTTER_DOWNLOADS: Map<Platform, InstallRecipe.Download> = mapOf(
    Platform.MAC_ARM64 to flutter(
      "macos/flutter_macos_arm64_$FLUTTER_VERSION-stable.zip",
      "b68ccf5b6632f71ab0c8c7071e9e5017880933a311c164a51c7d03719f7d9578",
      InstallRecipe.Archive.ZIP,
    ),
    Platform.MAC_X64 to flutter(
      "macos/flutter_macos_$FLUTTER_VERSION-stable.zip",
      "8f88d13c530affd56b358f0ca81468e44c58c9ce74bfc5c1e691766a994227cb",
      InstallRecipe.Archive.ZIP,
    ),
    Platform.LINUX_X64 to flutter(
      "linux/flutter_linux_$FLUTTER_VERSION-stable.tar.xz",
      "7a625ddf6a3370342e36e9a8b81092150f02455457ba81a17286e1ad0fd71462",
      InstallRecipe.Archive.TAR,
    ),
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

  /**
   * The `php` command. The `php` of the user wins over the pinned static PHP, because the project can need its extensions,
   * for example Xdebug. The pinned version installs only when this computer has no `php`.
   *
   * Plugin version 0.2.10 and earlier installed the same static PHP as `php-runtime`. That install is also used.
   */
  val PHP: Tool = Tool(
    "php",
    CoreBundle.message("tool.php"),
    fallbacks = { ToolLocator.managedVersions("php-runtime").map { it.resolve("php") } },
    recipe = InstallRecipe.forCurrentPlatform(PHP_DOWNLOADS),
    systemFirst = true,
  )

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
   * The pinned SDK is approximately 1.5 GB as an archive. The install shows the download progress.
   */
  val FLUTTER: Tool = Tool(
    "flutter",
    CoreBundle.message("tool.flutter"),
    preferred = { listOfNotNull(System.getenv("FLUTTER_ROOT")?.takeIf { it.isNotBlank() }?.let { Path.of(it, "bin", "flutter") }) },
    fallbacks = {
      listOf(home.resolve("flutter/bin/flutter"), home.resolve("development/flutter/bin/flutter")) +
        homebrewCasks("flutter").map { it.resolve("flutter/bin/flutter") }
    },
    recipe = InstallRecipe.forCurrentPlatform(FLUTTER_DOWNLOADS),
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

  private fun php(name: String, checksum: String) = InstallRecipe.Download(
    url = "https://dl.static-php.dev/static-php-cli/common/php-$PHP_VERSION-cli-$name.tar.gz",
    checksum = checksum,
    version = PHP_VERSION,
    executable = "php",
    archive = InstallRecipe.Archive.TAR,
  )

  private fun flutter(path: String, checksum: String, archive: InstallRecipe.Archive) = InstallRecipe.Download(
    url = "https://storage.googleapis.com/flutter_infra_release/releases/stable/$path",
    checksum = checksum,
    version = FLUTTER_VERSION,
    executable = "flutter/bin/flutter",
    archive = archive,
  )

  private fun homebrewCasks(name: String): List<Path> =
    listOf(Path.of("/opt/homebrew/Caskroom", name), Path.of("/usr/local/Caskroom", name))
      .filter { it.isDirectory() }
      .flatMap { it.listDirectoryEntries() }
      .filter { it.isDirectory() }
}

/** Registers [SdkTools] on the settings page ReStudio > Tools. */
class SdkToolProvider : ToolProvider {
  override fun tools(): List<Tool> = SdkTools.ALL
}
