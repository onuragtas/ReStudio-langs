package dev.restudio.core.update

import junit.framework.TestCase
import java.nio.file.Files
import java.nio.file.Path

class PluginUpdatesTest : TestCase() {
  private val manifest = """{"version":"0.2.51","plugins":{
    "core":{"file":"core-0.2.51.zip","sha256":"AB12"},
    "data":{"file":"data-0.2.51.zip","sha256":"cd34"}}}"""

  fun `test the manifest of a release`() {
    val release = PluginUpdates.parse(manifest)
    assertEquals("0.2.51", release.version)
    assertEquals(PluginFile("core-0.2.51.zip", "ab12"), release.files["core"])
    assertEquals("https://github.com/onuragtas/ReStudio-langs/releases/download/v0.2.51/data-0.2.51.zip",
                 PluginUpdates.fileUrl(PluginUpdates.MANIFEST_URL, release.version, release.files.getValue("data")))
    assertEquals("http://127.0.0.1:8000/x/data-0.2.51.zip",
                 PluginUpdates.fileUrl("http://127.0.0.1:8000/x/plugins.json", release.version, release.files.getValue("data")))
    assertTrue(runCatching { PluginUpdates.parse("""{"version":"0.2.51-SNAPSHOT","plugins":{}}""") }.exceptionOrNull() is IllegalArgumentException)
  }

  fun `test only older ReStudio release plugins get an update`() {
    val release = PluginUpdates.parse(manifest)
    val loaded = listOf(
      LoadedPlugin("dev.restudio.core", "0.2.50", null),
      LoadedPlugin("dev.restudio.data", "0.2.51", null),
      LoadedPlugin("dev.restudio.go", "0.2.50", null),
      LoadedPlugin("dev.restudio.php", "0.1.0-SNAPSHOT", null),
      LoadedPlugin("com.redhat.devtools.lsp4ij", "0.2.0", null),
    )
    assertEquals(listOf("dev.restudio.core"), PluginUpdates.updates(release, loaded).map { it.plugin.id })
    assertEquals("core-0.2.51.zip", PluginUpdates.updates(release, loaded).single().file.name)
    assertEquals(emptyList<PluginUpdate>(), PluginUpdates.updates(release, listOf(LoadedPlugin("dev.restudio.core", "0.2.52", null))))
  }

  fun `test an update replaces only a copy in the plugins directory`() {
    val plugins = Path.of("/Users/u/Library/Application Support/ReStudio/ReStudio2026.3/plugins")
    val inPlugins = LoadedPlugin("dev.restudio.core", "0.2.50", plugins.resolve("core"))
    val inIde = LoadedPlugin("dev.restudio.core", "0.2.50", Path.of("/Applications/ReStudio.app/Contents/restudio-plugins/core"))
    assertEquals(plugins.resolve("core"), PluginUpdates.replaceable(inPlugins, plugins))
    assertNull(PluginUpdates.replaceable(inIde, plugins))
    assertNull(PluginUpdates.replaceable(LoadedPlugin("dev.restudio.core", "0.2.50", null), plugins))
  }

  fun `test the checksum of a file`() {
    val file = Files.createTempFile("restudio", ".zip")
    try {
      Files.writeString(file, "abc")
      assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", PluginUpdates.sha256(file))
    }
    finally {
      Files.delete(file)
    }
  }
}
