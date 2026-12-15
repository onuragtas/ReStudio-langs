package dev.restudio.data.consul

import com.intellij.ide.util.PropertiesComponent
import java.nio.file.Files
import java.nio.file.Path

/**
 * The places in the IDE project for the files of one Consul project. [folder] is for all the files, or null when the
 * user did not select one. [files] has the files with a place of their own: the path in Consul, then the place.
 * All the environments of the Consul project use the same places.
 *
 * A place below the project folder is relative to it, so the project can move.
 */
data class ApplyTargets(val folder: String? = null, val files: Map<String, String> = emptyMap()) {
  fun save(properties: PropertiesComponent, consulProject: String) {
    properties.setValue(FOLDER_KEY + consulProject, folder)
    properties.setList(FILES_KEY + consulProject, files.map { (path, place) -> "$path\t$place" }.ifEmpty { null })
  }

  companion object {
    private const val FOLDER_KEY = "restudio.data.consul.folder."
    private const val FILES_KEY = "restudio.data.consul.files."

    fun load(properties: PropertiesComponent, consulProject: String): ApplyTargets = ApplyTargets(
      properties.getValue(FOLDER_KEY + consulProject),
      properties.getList(FILES_KEY + consulProject).orEmpty().filter { '\t' in it }.associate { it.substringBefore('\t') to it.substringAfter('\t') },
    )

    /** The absolute path of [place], or null when it is not a path. An absolute [place] stays. */
    fun resolve(base: Path, place: String): Path? = runCatching { base.resolve(place.trim()).normalize() }.getOrNull()

    /** The file for [place]. A folder gets the file [name] in it. */
    fun resolveFile(base: Path, place: String, name: String): Path? {
      val path = resolve(base, place) ?: return null
      return if (place.trim().endsWith('/') || place.trim().endsWith('\\') || Files.isDirectory(path)) path.resolve(name) else path
    }

    /** The text for [path]: relative to [base] when it is below it. */
    fun show(base: Path, path: Path): String =
      (if (path.startsWith(base)) base.relativize(path) else path).toString().replace('\\', '/')
  }
}
