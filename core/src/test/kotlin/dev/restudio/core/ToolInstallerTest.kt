package dev.restudio.core

import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.util.io.NioFiles
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.system.CpuArch
import dev.restudio.core.sdk.Platform
import dev.restudio.core.sdk.SdkTools
import dev.restudio.core.sdk.Tool
import dev.restudio.core.sdk.ToolLocator
import dev.restudio.core.sdk.install.InstallRecipe
import dev.restudio.core.sdk.install.ToolInstallException
import dev.restudio.core.sdk.install.ToolInstaller
import java.nio.file.Files
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

class ToolInstallerTest : BasePlatformTestCase() {
  private val toolId = "restudio-test-${UUID.randomUUID()}"

  override fun tearDown() {
    try {
      NioFiles.deleteRecursively(ToolLocator.TOOLS_DIRECTORY.resolve(toolId))
    }
    finally {
      super.tearDown()
    }
  }

  fun `test each supported operating system and CPU has a platform`() {
    assertEquals(Platform.MAC_ARM64, Platform.of(mac = true, linux = false, cpu = CpuArch.ARM64))
    assertEquals(Platform.MAC_X64, Platform.of(mac = true, linux = false, cpu = CpuArch.X86_64))
    assertEquals(Platform.LINUX_ARM64, Platform.of(mac = false, linux = true, cpu = CpuArch.ARM64))
    assertEquals(Platform.LINUX_X64, Platform.of(mac = false, linux = true, cpu = CpuArch.X86_64))
    assertNull(Platform.of(mac = false, linux = false, cpu = CpuArch.X86_64))
  }

  fun `test the SDK tools have an archive for each platform`() {
    for (downloads in listOf(SdkTools.GO_DOWNLOADS, SdkTools.DOTNET_DOWNLOADS, SdkTools.NODE_DOWNLOADS)) {
      assertEquals(Platform.entries.toSet(), downloads.keys)
      downloads.values.forEach { assertEquals(InstallRecipe.Archive.TAR, it.archive) }
    }
    assertEquals(InstallRecipe.forCurrentPlatform(SdkTools.DOTNET_DOWNLOADS), SdkTools.DOTNET.recipe)
  }

  fun `test the Node install also gives npm`() {
    assertSame(SdkTools.NODE, ToolInstaller.installerOf(SdkTools.NPM))
    assertSame(SdkTools.NODE, ToolInstaller.installerOf(SdkTools.NODE))
    assertNull(ToolInstaller.installerOf(SdkTools.PHP))
  }

  fun `test a download with a SHA-512 checksum installs`() {
    val file = Files.createTempFile("restudio-tool", ".sh")
    Files.writeString(file, "#!/bin/sh\necho ok\n")
    val checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512").digest(Files.readAllBytes(file)))
    val recipe = InstallRecipe.Download(file.toUri().toString(), checksum, "1.0", fileName = "tool")
    val tool = Tool(toolId, toolId, recipe = recipe)

    val executable = ToolInstaller.installNow(tool, recipe, EmptyProgressIndicator())

    assertEquals(ToolInstaller.versionDirectory(tool, recipe).resolve("tool"), executable)
    assertTrue(Files.isExecutable(executable))
    assertEquals(executable, ToolInstaller.installedPath(tool, recipe))
  }

  fun `test a download with a wrong checksum does not install`() {
    val file = Files.createTempFile("restudio-tool", ".sh")
    val recipe = InstallRecipe.Download(file.toUri().toString(), "0".repeat(64), "1.0", fileName = "tool")
    val tool = Tool(toolId, toolId, recipe = recipe)

    assertThrows(ToolInstallException::class.java) { ToolInstaller.installNow(tool, recipe, EmptyProgressIndicator()) }
    assertNull(ToolInstaller.installedPath(tool, recipe))
  }
}
