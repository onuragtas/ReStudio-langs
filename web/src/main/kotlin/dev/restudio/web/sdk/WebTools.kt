package dev.restudio.web.sdk

import dev.restudio.core.sdk.Tool
import dev.restudio.core.sdk.ToolProvider
import dev.restudio.core.sdk.install.InstallRecipe
import dev.restudio.core.sdk.install.ToolInstaller
import dev.restudio.web.WebBundle
import org.jetbrains.annotations.Nls
import java.nio.file.Path

/**
 * The web language servers and the js-debug adapter with their pinned versions.
 *
 * npm installs a server on first use. When Node.js is missing, the IDE installs it first.
 * The `node_modules/.bin` of the project wins over the pinned server (see [NodeSdk.serverCommand]).
 */
object WebTools {
  private const val LANGSERVERS_VERSION = "4.10.0"

  val VTSLS: Tool = Tool("vtsls", WebBundle.message("tool.vtsls"), recipe = InstallRecipe.Npm("@vtsls/language-server", "0.3.0", "vtsls"))

  /** Vue LS. vtsls loads `@vue/typescript-plugin` from the same install (see `VueBridge`). */
  val VUE: Tool = Tool(
    "vue-language-server",
    WebBundle.message("tool.vue"),
    recipe = InstallRecipe.Npm("@vue/language-server", "3.4.1", "vue-language-server", listOf("@vue/typescript-plugin@3.4.1")),
  )

  val ANGULAR: Tool = Tool("ngserver", WebBundle.message("tool.angular"), recipe = InstallRecipe.Npm("@angular/language-server", "22.3.3", "ngserver"))

  val TAILWIND: Tool = Tool(
    "tailwindcss-language-server",
    WebBundle.message("tool.tailwind"),
    recipe = InstallRecipe.Npm("@tailwindcss/language-server", "0.16.0", "tailwindcss-language-server"),
  )

  /** The HTML server of vscode-langservers-extracted. Its install also gives the CSS, JSON and ESLint servers. */
  val HTML: Tool = Tool(
    "vscode-html-language-server",
    WebBundle.message("tool.html"),
    recipe = InstallRecipe.Npm("vscode-langservers-extracted", LANGSERVERS_VERSION, "vscode-html-language-server"),
  )

  val CSS: Tool = extracted("vscode-css-language-server", WebBundle.message("tool.css"))

  val JSON: Tool = extracted("vscode-json-language-server", WebBundle.message("tool.json"))

  val ESLINT: Tool = extracted("vscode-eslint-language-server", WebBundle.message("tool.eslint"))

  /** The DAP server of vscode-js-debug. It is a script for `node`. */
  val JS_DEBUG: Tool = Tool(
    "js-debug",
    WebBundle.message("tool.js.debug"),
    executable = "dapDebugServer.js",
    recipe = InstallRecipe.Download(
      url = "https://github.com/microsoft/vscode-js-debug/releases/download/v1.140.1/js-debug-dap-v1.140.1.tar.gz",
      checksum = "c72fab31bcbfdce6ad1f42adfd28eff8d4681dd3b03b5e2e6f9e72e6f9927faf",
      version = "1.140.1",
      executable = "js-debug/src/dapDebugServer.js",
      archive = InstallRecipe.Archive.TAR,
    ),
  )

  val ALL: List<Tool> = listOf(VTSLS, VUE, ANGULAR, TAILWIND, HTML, CSS, JSON, ESLINT, JS_DEBUG)

  /** A server of vscode-langservers-extracted other than HTML: it is a link next to the managed HTML server. */
  private fun extracted(command: String, @Nls displayName: String): Tool = Tool(
    command,
    displayName,
    fallbacks = { listOfNotNull(managedSibling(HTML, command)) },
    providedBy = HTML,
  )

  private fun managedSibling(tool: Tool, command: String): Path? =
    tool.recipe?.let { ToolInstaller.installedPath(tool, it) }?.resolveSibling(command)
}

/** Registers [WebTools] on the settings page ReStudio > Tools. */
class WebToolProvider : ToolProvider {
  override fun tools(): List<Tool> = WebTools.ALL
}
