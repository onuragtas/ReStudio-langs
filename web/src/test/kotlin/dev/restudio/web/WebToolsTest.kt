package dev.restudio.web

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.core.sdk.ToolRegistry
import dev.restudio.core.sdk.install.InstallRecipe
import dev.restudio.core.sdk.install.ToolInstaller
import dev.restudio.web.sdk.WebTools

class WebToolsTest : BasePlatformTestCase() {
  fun `test the plugin registers each web server with an install`() {
    for (tool in WebTools.ALL) {
      assertSame(tool, ToolRegistry.find(tool.id))
      assertNotNull(tool.id, ToolInstaller.installerOf(tool))
    }
  }

  fun `test the CSS, JSON and ESLint servers come with the HTML server`() {
    for (tool in listOf(WebTools.CSS, WebTools.JSON, WebTools.ESLINT)) {
      assertSame(WebTools.HTML, ToolInstaller.installerOf(tool))
    }
    assertEquals("vscode-langservers-extracted", (WebTools.HTML.recipe as InstallRecipe.Npm).packageName)
  }

  fun `test the npm servers need npm and js-debug is a download`() {
    assertEquals("npm", WebTools.VTSLS.recipe!!.requires)
    assertNull(WebTools.JS_DEBUG.recipe!!.requires)
    assertEquals("js-debug/src/dapDebugServer.js", WebTools.JS_DEBUG.recipe!!.executable)
  }
}
