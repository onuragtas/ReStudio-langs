package dev.restudio.dotnet

import com.intellij.openapi.util.io.NioFiles
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.core.sdk.Platform
import dev.restudio.core.sdk.ToolRegistry
import dev.restudio.dotnet.project.DotnetProject
import dev.restudio.dotnet.sdk.DotnetRuntimes
import dev.restudio.dotnet.sdk.DotnetRuntimes.Need
import java.nio.file.Files
import java.nio.file.Path

/**
 * The runtime of an app is not the SDK. A `net9.0` app failed on the managed SDK 10 root with
 * "You must install or update .NET to run this application" (Framework 'Microsoft.NETCore.App', version '9.0.0').
 */
class DotnetRuntimesTest : BasePlatformTestCase() {
  private val roots = mutableListOf<Path>()

  override fun tearDown() {
    try {
      roots.forEach(NioFiles::deleteRecursively)
    }
    finally {
      super.tearDown()
    }
  }

  fun `test the channel comes from the target framework`() {
    assertEquals("9.0", DotnetRuntimes.channel("net9.0"))
    assertEquals("8.0", DotnetRuntimes.channel("net8.0-windows"))
    assertEquals("10.0", DotnetRuntimes.channel("NET10.0"))
    assertNull(DotnetRuntimes.channel("net48"))
    assertNull(DotnetRuntimes.channel("netstandard2.1"))
    assertNull(DotnetRuntimes.channel("netcoreapp3.1"))
  }

  fun `test a web project needs ASP NET Core`() {
    val web = DotnetProject.parse(Path.of("/p/Api/Api.csproj"), """<Project Sdk="Microsoft.NET.Sdk.Web"><PropertyGroup><TargetFramework>net9.0</TargetFramework></PropertyGroup></Project>""")
    assertEquals(Need("9.0", aspNetCore = true), DotnetRuntimes.need(web))
    val console = DotnetProject.parse(Path.of("/p/Tool/Tool.csproj"), """<Project Sdk="Microsoft.NET.Sdk"><PropertyGroup><TargetFramework>net8.0</TargetFramework></PropertyGroup></Project>""")
    assertEquals(Need("8.0", aspNetCore = false), DotnetRuntimes.need(console))
  }

  fun `test the runtimeconfig of the build output decides`() {
    val output = temp().resolve("bin/Debug/net9.0")
    Files.createDirectories(output)
    Files.writeString(output.resolve("app.runtimeconfig.json"), """
      {"runtimeOptions":{"tfm":"net9.0","frameworks":[
        {"name":"Microsoft.NETCore.App","version":"9.0.0"},{"name":"Microsoft.AspNetCore.App","version":"9.0.0"}]}}
    """.trimIndent())
    assertEquals(Need("9.0", aspNetCore = true), DotnetRuntimes.runtimeConfig(output.resolve("app.dll")))
    Files.writeString(output.resolve("tool.runtimeconfig.json"), """{"runtimeOptions":{"framework":{"name":"Microsoft.NETCore.App","version":"8.0.0"}}}""")
    assertEquals(Need("8.0", aspNetCore = false), DotnetRuntimes.runtimeConfig(output.resolve("tool.dll")))
    assertNull(DotnetRuntimes.runtimeConfig(output.resolve("missing.dll")))
  }

  fun `test a root has a runtime only with each framework of the channel`() {
    val root = temp()
    Files.createDirectories(root.resolve("shared/Microsoft.NETCore.App/10.0.16"))
    assertFalse(DotnetRuntimes.has(root, Need("9.0", aspNetCore = false)))
    Files.createDirectories(root.resolve("shared/Microsoft.NETCore.App/9.0.23"))
    assertTrue(DotnetRuntimes.has(root, Need("9.0", aspNetCore = false)))
    assertFalse(DotnetRuntimes.has(root, Need("9.0", aspNetCore = true)))
    Files.createDirectories(root.resolve("shared/Microsoft.AspNetCore.App/9.0.23"))
    assertTrue(DotnetRuntimes.has(root, Need("9.0", aspNetCore = true)))
  }

  fun `test the link puts the runtime frameworks into the SDK root`() {
    val runtime = temp()
    Files.createDirectories(runtime.resolve("shared/Microsoft.NETCore.App/9.0.23"))
    Files.createDirectories(runtime.resolve("shared/Microsoft.AspNetCore.App/9.0.23"))
    val sdk = temp()
    Files.createDirectories(sdk.resolve("shared/Microsoft.NETCore.App/10.0.16"))
    DotnetRuntimes.link(runtime, sdk)
    DotnetRuntimes.link(runtime, sdk)
    assertTrue(Files.isSymbolicLink(sdk.resolve("shared/Microsoft.NETCore.App/9.0.23")))
    assertTrue(DotnetRuntimes.has(sdk, Need("9.0", aspNetCore = true)))
    assertTrue(Files.isDirectory(sdk.resolve("shared/Microsoft.NETCore.App/10.0.16")))
  }

  fun `test each channel has a runtime archive for each platform`() {
    assertEquals(setOf("8.0", "9.0"), DotnetRuntimes.DOWNLOADS.keys)
    for ((channel, downloads) in DotnetRuntimes.DOWNLOADS) {
      assertEquals(Platform.entries.toSet(), downloads.keys)
      downloads.values.forEach {
        assertTrue(it.url, it.url.contains("/aspnetcore-runtime-$channel."))
        assertEquals(128, it.checksum.length)
        assertEquals("dotnet", it.executable)
      }
    }
    assertSame(DotnetRuntimes.TOOLS.getValue("9.0"), ToolRegistry.find("dotnet-runtime-9.0"))
  }

  private fun temp(): Path = Files.createTempDirectory("restudio-runtime").also(roots::add)
}
