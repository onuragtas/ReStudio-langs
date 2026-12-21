package dev.restudio.core.update

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.util.text.VersionComparatorUtil
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** A plugin zip of a release: the file name and its SHA-256. */
data class PluginFile(val name: String, val sha256: String)

/** A release of the ReStudio plugins: the version and the zip of each plugin, by the short name (`core`, `data`). */
data class PluginRelease(val version: String, val files: Map<String, PluginFile>)

/** A loaded ReStudio plugin: the ID, the version and the directory. */
data class LoadedPlugin(val id: String, val version: String, val path: Path?)

/** One plugin to update: the loaded plugin and its zip in the release. */
data class PluginUpdate(val plugin: LoadedPlugin, val file: PluginFile)

/**
 * The rules of the ReStudio plugin updates. The IDE contains the plugins in its signed directory, and it loads them
 * through the `plugin.path` property. An update goes into the plugins directory of the user. The IDE then loads the
 * newer copy (`restudio.plugin.path.updates`). A plugin update thus needs no IDE release.
 */
object PluginUpdates {
  /** The manifest of the newest release. GitHub sends the asset of the newest release without an API call. */
  const val MANIFEST_URL = "https://github.com/onuragtas/ReStudio-langs/releases/latest/download/plugins.json"

  /** Another manifest URL, for a test. Its zips are next to it. */
  const val URL_PROPERTY = "restudio.plugin.updates.url"

  fun manifestUrl(): String = System.getProperty(URL_PROPERTY)?.takeIf { it.isNotBlank() } ?: MANIFEST_URL

  /**
   * The URL of a zip of the release. For GitHub it names the version, so a newer release during the download does not
   * change the file. For another manifest URL, the zip is in the same directory.
   */
  fun fileUrl(manifestUrl: String, version: String, file: PluginFile): String =
    if (manifestUrl == MANIFEST_URL) "https://github.com/onuragtas/ReStudio-langs/releases/download/v$version/${file.name}"
    else manifestUrl.substringBeforeLast('/') + "/" + file.name

  const val ID_PREFIX = "dev.restudio."

  /** The IDE property that lets a newer installed copy win. An IDE without it ignores the update. */
  const val IDE_PROPERTY = "restudio.plugin.path.updates"

  /** Set it to `false` to stop the checks, for example in the UI tests. */
  const val CHECK_PROPERTY = "restudio.plugin.updates"

  private val RELEASE_VERSION = Regex("""\d+\.\d+\.\d+""")

  /** Reads `plugins.json`: `{"version": "0.2.51", "plugins": {"core": {"file": "core-0.2.51.zip", "sha256": "…"}}}`. */
  fun parse(json: String): PluginRelease {
    val root = JsonParser.parseString(json).asJsonObject
    val version = root.get("version").asString
    require(RELEASE_VERSION.matches(version)) { "Not a release version: $version" }
    val files = root.getAsJsonObject("plugins").entrySet().associate { (name, value) ->
      val file = value as JsonObject
      name to PluginFile(file.get("file").asString, file.get("sha256").asString.lowercase())
    }
    return PluginRelease(version, files)
  }

  /** The plugins of [loaded] that [release] makes newer. A plugin of a development build is never updated. */
  fun updates(release: PluginRelease, loaded: List<LoadedPlugin>): List<PluginUpdate> = loaded.mapNotNull { plugin ->
    if (!plugin.id.startsWith(ID_PREFIX) || !RELEASE_VERSION.matches(plugin.version)) return@mapNotNull null
    if (VersionComparatorUtil.compare(release.version, plugin.version) <= 0) return@mapNotNull null
    release.files[plugin.id.removePrefix(ID_PREFIX)]?.let { PluginUpdate(plugin, it) }
  }

  /**
   * The directory that an update can replace: a copy in [pluginsDir] from an earlier update. A plugin of the IDE
   * directory gives null, because the update must not change the signed IDE.
   */
  fun replaceable(plugin: LoadedPlugin, pluginsDir: Path): Path? {
    val path = plugin.path?.toAbsolutePath()?.normalize() ?: return null
    return path.takeIf { it.startsWith(pluginsDir.toAbsolutePath().normalize()) }
  }

  fun sha256(file: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(file).use { input ->
      val buffer = ByteArray(64 * 1024)
      while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        digest.update(buffer, 0, read)
      }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }
}
