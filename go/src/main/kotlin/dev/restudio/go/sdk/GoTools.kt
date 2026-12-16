package dev.restudio.go.sdk

import dev.restudio.core.sdk.Platform
import dev.restudio.core.sdk.Tool
import dev.restudio.core.sdk.ToolProvider
import dev.restudio.core.sdk.install.InstallRecipe
import dev.restudio.go.GoBundle

/**
 * The Go tools with their pinned versions. `go install` installs gopls and Delve on first use.
 * The IDE downloads the golangci-lint release archive on first use.
 */
object GoTools {
  private const val GOLANGCI_LINT_VERSION = "2.15.0"

  /** The release archives of golangci-lint with the SHA-256 from `golangci-lint-<version>-checksums.txt`. */
  val GOLANGCI_LINT_DOWNLOADS: Map<Platform, InstallRecipe.Download> = mapOf(
    Platform.MAC_ARM64 to golangciLint("darwin-arm64", "d1e409481a8ca846c4bc97e781eb5cb1bd5c23353a0b3977a1cbda1b1b6447d5"),
    Platform.MAC_X64 to golangciLint("darwin-amd64", "767b899a28285e88ded2823d5dcc4bc5ef681173eb2d80f029a7b17ee4ece3b8"),
    Platform.LINUX_ARM64 to golangciLint("linux-arm64", "b4d8f17068b35ee6060cc2f69a16fb48740d706fbba81661c318649c114a6998"),
    Platform.LINUX_X64 to golangciLint("linux-amd64", "9b7fe6a6bf6334b98decf8d86b11415ea7889afdabdd1959fdce23af2a9ebcea"),
  )

  val GOPLS: Tool = Tool(
    "gopls",
    GoBundle.message("tool.gopls"),
    recipe = InstallRecipe.GoInstall("golang.org/x/tools/gopls", "v0.24.0"),
  )

  val DLV: Tool = Tool(
    "dlv",
    GoBundle.message("tool.dlv"),
    recipe = InstallRecipe.GoInstall(
      "github.com/go-delve/delve/cmd/dlv", "v1.27.2-restudio.1",
      // After a breakpoint of an other goroutine interrupts a step, Delve 1.27.2 refuses each further step. It waits for "Continue".
      patch = InstallRecipe.GoPatch(
        root = "github.com/go-delve/delve",
        release = "v1.27.2",
        file = "service/dap/server.go",
        old = "if stopReason == proc.StopManual {\n\t\t\tif err := s.debugger.CancelNext()",
        new = "if stopReason == proc.StopManual || state.NextInProgress {\n\t\t\tif err := s.debugger.CancelNext()",
      ),
    ),
  )

  val GOLANGCI_LINT: Tool = Tool(
    "golangci-lint",
    GoBundle.message("tool.golangci.lint"),
    recipe = InstallRecipe.forCurrentPlatform(GOLANGCI_LINT_DOWNLOADS),
  )

  /** The archive has the directory `golangci-lint-<version>-<platform>` with the executable in it. */
  private fun golangciLint(platform: String, checksum: String): InstallRecipe.Download {
    val name = "golangci-lint-$GOLANGCI_LINT_VERSION-$platform"
    return InstallRecipe.Download(
      url = "https://github.com/golangci/golangci-lint/releases/download/v$GOLANGCI_LINT_VERSION/$name.tar.gz",
      checksum = checksum,
      version = GOLANGCI_LINT_VERSION,
      executable = "$name/golangci-lint",
      archive = InstallRecipe.Archive.TAR,
    )
  }
}

/** Registers [GoTools] on the settings page ReStudio > Tools. */
class GoToolProvider : ToolProvider {
  override fun tools(): List<Tool> = listOf(GoTools.GOPLS, GoTools.DLV, GoTools.GOLANGCI_LINT)
}
