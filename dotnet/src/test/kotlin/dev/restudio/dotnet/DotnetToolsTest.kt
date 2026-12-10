package dev.restudio.dotnet

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.core.sdk.Platform
import dev.restudio.core.sdk.SdkTools
import dev.restudio.core.sdk.ToolRegistry
import dev.restudio.core.sdk.install.InstallRecipe
import dev.restudio.dotnet.sdk.DotnetTools

class DotnetToolsTest : BasePlatformTestCase() {
  fun `test the plugin registers netcoredbg with its pinned download`() {
    assertSame(DotnetTools.NETCOREDBG, ToolRegistry.find("netcoredbg"))
    assertEquals(InstallRecipe.forCurrentPlatform(DotnetTools.NETCOREDBG_DOWNLOADS), DotnetTools.NETCOREDBG.recipe)
  }

  fun `test netcoredbg has a download for each platform with a Samsung build`() {
    val downloads = DotnetTools.NETCOREDBG_DOWNLOADS
    assertEquals(setOf(Platform.MAC_ARM64, Platform.LINUX_ARM64, Platform.LINUX_X64), downloads.keys)
    assertEquals(InstallRecipe.Archive.ZIP, downloads.getValue(Platform.MAC_ARM64).archive)
    assertEquals(InstallRecipe.Archive.TAR, downloads.getValue(Platform.LINUX_X64).archive)
    assertTrue(downloads.getValue(Platform.LINUX_X64).url.endsWith("/netcoredbg-linux-amd64.tar.gz"))
    downloads.values.forEach { assertEquals("netcoredbg/netcoredbg", it.executable) }
  }

  fun `test the language servers need the dotnet tool that the IDE can install`() {
    assertEquals("dotnet", DotnetTools.ROSLYN.recipe!!.requires)
    assertSame(SdkTools.DOTNET, ToolRegistry.find("dotnet"))
    assertEquals(Platform.entries.toSet(), SdkTools.DOTNET_DOWNLOADS.keys)
    SdkTools.DOTNET_DOWNLOADS.values.forEach {
      assertEquals("dotnet", it.executable)
      assertEquals(128, it.checksum.length)
    }
  }
}
