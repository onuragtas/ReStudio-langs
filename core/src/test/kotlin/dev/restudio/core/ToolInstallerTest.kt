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
    for (downloads in listOf(SdkTools.GO_DOWNLOADS, SdkTools.DOTNET_DOWNLOADS, SdkTools.NODE_DOWNLOADS, SdkTools.PHP_DOWNLOADS)) {
      assertEquals(Platform.entries.toSet(), downloads.keys)
      downloads.values.forEach { assertEquals(InstallRecipe.Archive.TAR, it.archive) }
    }
    assertEquals(InstallRecipe.forCurrentPlatform(SdkTools.DOTNET_DOWNLOADS), SdkTools.DOTNET.recipe)
    assertEquals(InstallRecipe.forCurrentPlatform(SdkTools.PHP_DOWNLOADS), SdkTools.PHP.recipe)
    assertEquals(InstallRecipe.forCurrentPlatform(SdkTools.FLUTTER_DOWNLOADS), SdkTools.FLUTTER.recipe)
  }

  fun `test each SDK archive gives the right executable`() {
    val expected = mapOf(
      SdkTools.GO_DOWNLOADS to "go/bin/go",
      SdkTools.DOTNET_DOWNLOADS to "dotnet",
      SdkTools.PHP_DOWNLOADS to "php",
      SdkTools.FLUTTER_DOWNLOADS to "flutter/bin/flutter",
    )
    for ((downloads, executable) in expected) {
      downloads.values.forEach { assertEquals(executable, it.executable) }
    }
    SdkTools.NODE_DOWNLOADS.values.forEach { assertTrue(it.executable, it.executable.matches(Regex("node-v[0-9.]+-[a-z]+-[a-z0-9]+/bin/node"))) }
    for (downloads in expected.keys + SdkTools.NODE_DOWNLOADS) {
      downloads.values.forEach { recipe ->
        assertTrue(recipe.url, recipe.url.startsWith("https://"))
        assertTrue(recipe.checksum, recipe.checksum.matches(Regex("[0-9a-f]{64}|[0-9a-f]{128}")))
        assertTrue(recipe.url, recipe.url.contains(recipe.version))
      }
    }
  }

  fun `test the Flutter SDK has an archive for each platform with a Google build`() {
    assertEquals(setOf(Platform.MAC_ARM64, Platform.MAC_X64, Platform.LINUX_X64), SdkTools.FLUTTER_DOWNLOADS.keys)
    val mac = SdkTools.FLUTTER_DOWNLOADS.getValue(Platform.MAC_ARM64)
    assertEquals(InstallRecipe.Archive.ZIP, mac.archive)
    assertTrue(mac.url.endsWith("/stable/macos/flutter_macos_arm64_${mac.version}-stable.zip"))
    assertEquals(InstallRecipe.Archive.ZIP, SdkTools.FLUTTER_DOWNLOADS.getValue(Platform.MAC_X64).archive)
    val linux = SdkTools.FLUTTER_DOWNLOADS.getValue(Platform.LINUX_X64)
    assertEquals(InstallRecipe.Archive.TAR, linux.archive)
    assertTrue(linux.url.endsWith("/stable/linux/flutter_linux_${linux.version}-stable.tar.xz"))
  }

  fun `test the php of the user wins over the pinned PHP`() {
    val recipe = InstallRecipe.Download("file:///none", "0".repeat(64), "1.0", executable = "php")
    val pinned = Files.createDirectories(ToolLocator.TOOLS_DIRECTORY.resolve(toolId).resolve("1.0")).resolve("php")
    Files.writeString(pinned, "#!/bin/sh\n")
    NioFiles.setExecutable(pinned)
    val user = Files.createTempDirectory("restudio-php").resolve("php")
    Files.writeString(user, "#!/bin/sh\n")
    NioFiles.setExecutable(user)
    try {
      val systemFirst = Tool(toolId, toolId, executable = "php", fallbacks = { listOf(user) }, recipe = recipe, systemFirst = true)
      val pinnedFirst = Tool(toolId, toolId, executable = "php", fallbacks = { listOf(user) }, recipe = recipe)
      // The real PATH can have a php. Thus the test only checks that the pinned PHP is not the first choice.
      assertFalse(ToolLocator.detect(systemFirst) == pinned)
      assertEquals(pinned, ToolLocator.detect(pinnedFirst))
      Files.delete(user)
      val withoutUser = Tool(toolId, toolId, executable = "$toolId-missing", recipe = recipe, systemFirst = true)
      assertEquals(pinned, ToolLocator.detect(withoutUser))
    }
    finally {
      NioFiles.deleteRecursively(user.parent)
    }
  }

  fun `test a tar xz archive unpacks with the executable bit`() {
    val source = Files.createTempDirectory("restudio-xz")
    try {
      val bin = Files.createDirectories(source.resolve("sdk/bin")).resolve("tool")
      Files.writeString(bin, "#!/bin/sh\necho ok\n")
      NioFiles.setExecutable(bin)
      val archive = source.resolve("sdk.tar.xz")
      val process = ProcessBuilder("tar", "-cJf", archive.toString(), "-C", source.toString(), "sdk").inheritIO().start()
      assertEquals(0, process.waitFor())
      val checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(archive)))
      val recipe = InstallRecipe.Download(archive.toUri().toString(), checksum, "1.0", executable = "sdk/bin/tool", archive = InstallRecipe.Archive.TAR)
      val executable = ToolInstaller.installNow(Tool(toolId, toolId, recipe = recipe), recipe, EmptyProgressIndicator())
      assertTrue(Files.isExecutable(executable))
    }
    finally {
      NioFiles.deleteRecursively(source)
    }
  }

  fun `test a dotnet with an old SDK is not used`() {
    val root = Files.createTempDirectory("restudio-dotnet")
    try {
      val dotnet = Files.writeString(root.resolve("dotnet"), "#!/bin/sh\n")
      Files.createDirectories(root.resolve("sdk/9.0.300"))
      assertFalse(SdkTools.hasDotnetSdk(dotnet, SdkTools.MIN_DOTNET_SDK))
      assertFalse(SdkTools.DOTNET.accepts(dotnet))
      Files.createDirectories(root.resolve("sdk/10.0.100"))
      assertTrue(SdkTools.DOTNET.accepts(dotnet))
    }
    finally {
      NioFiles.deleteRecursively(root)
    }
  }

  fun `test a Homebrew dotnet script uses the SDKs in libexec`() {
    val root = Files.createTempDirectory("restudio-dotnet")
    try {
      val dotnet = Files.createDirectories(root.resolve("bin")).resolve("dotnet")
      Files.writeString(dotnet, "#!/bin/sh\n")
      Files.createDirectories(root.resolve("libexec/sdk/10.0.405"))
      assertTrue(SdkTools.hasDotnetSdk(dotnet, 10))
      assertFalse(SdkTools.hasDotnetSdk(dotnet, 11))
    }
    finally {
      NioFiles.deleteRecursively(root)
    }
  }

  fun `test the Node install also gives npm`() {
    assertSame(SdkTools.NODE, ToolInstaller.installerOf(SdkTools.NPM))
    assertSame(SdkTools.NODE, ToolInstaller.installerOf(SdkTools.NODE))
    assertSame(SdkTools.PHP, ToolInstaller.installerOf(SdkTools.PHP))
    assertSame(SdkTools.FLUTTER, ToolInstaller.installerOf(SdkTools.FLUTTER))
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
