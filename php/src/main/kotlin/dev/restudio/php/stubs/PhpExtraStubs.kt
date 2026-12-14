package dev.restudio.php.stubs

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.PathManager
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText

/**
 * Definitions of PHP functions that the language servers do not know.
 *
 * Phpactor and Intelephense contain the JetBrains stubs. These describe only the newest version of a PHP extension.
 * Version 2.0 of `ext-mongodb` removed the functions of `MongoDB\BSON`, for example `fromPHP` and
 * `toCanonicalExtendedJSON`. Thus a project with version 1 got "Function not found". The file `stubs/mongodb-1.php`
 * gives them back. It marks them as deprecated, with the replacement.
 */
object PhpExtraStubs {
  /** The name changes with the content, because Phpactor indexes a stub folder one time only. */
  const val DIRECTORY_NAME: String = "restudio-php-stubs-1"

  private const val MONGODB = "mongodb-1.php"
  private const val PHPACTOR_STUBS = "indexer.stub_paths"

  /** The folder with the stubs for the project in [root]. `null` when the project does not need them. */
  fun directory(root: Path): Path? {
    if (usesMongoDb2(read(root, "composer.json"), read(root, "composer.lock"))) return null
    val directory = PathManager.getSystemDir().resolve(DIRECTORY_NAME)
    val file = directory.resolve(MONGODB)
    if (!file.exists()) {
      Files.createDirectories(directory)
      val content = PhpExtraStubs::class.java.getResourceAsStream("/stubs/$MONGODB")!!.use { it.readBytes() }
      Files.write(file, content)
    }
    return directory
  }

  /** True when the project in [root] sets its own Phpactor stub folders. The options of the IDE would replace them. */
  fun hasOwnPhpactorStubs(root: Path): Boolean =
    listOf(".phpactor.json", ".phpactor.yml").any { read(root, it)?.contains(PHPACTOR_STUBS) == true }

  /** True when the Composer files say that the project runs with version 2 or later of the extension. */
  fun usesMongoDb2(composerJson: String?, composerLock: String?): Boolean {
    val lock = parse(composerLock)
    val library = listOf("packages", "packages-dev").flatMap { (lock?.get(it) as? JsonArray)?.toList().orEmpty() }
      .filterIsInstance<JsonObject>().firstOrNull { it.text("name") == "mongodb/mongodb" }?.text("version")
    if (library != null) return major(library).let { it != null && it >= 2 }
    val composer = parse(composerJson) ?: return false
    val constraint = listOf("ext-mongodb", "mongodb/mongodb").firstNotNullOfOrNull { (composer.get("require") as? JsonObject)?.text(it) }
    // With "^1.20 || ^2.0", the code must run with both versions, so the old functions can be there.
    val majors = constraint?.split('|')?.filter { it.isNotBlank() }?.map(::major).orEmpty()
    return majors.isNotEmpty() && majors.all { it != null && it >= 2 }
  }

  /** The Phpactor initialization options [existing] with the stub folder [path]. */
  fun phpactorOptions(existing: Any?, path: String): Any? {
    val json = when (existing) {
      null -> JsonObject()
      is JsonObject -> existing.deepCopy()
      else -> Gson().toJsonTree(existing) as? JsonObject ?: return existing
    }
    json.add(PHPACTOR_STUBS, plus(json.get(PHPACTOR_STUBS), path))
    return json
  }

  /** The LSP settings [existing] with [path] in `intelephense.environment.includePaths`. */
  fun intelephenseSettings(existing: Any?, path: String): Any? {
    val json = when (existing) {
      null -> JsonObject()
      is JsonObject -> existing.deepCopy()
      else -> return existing
    }
    val environment = json.child("intelephense").child("environment")
    environment.add("includePaths", plus(environment.get("includePaths"), path))
    return json
  }

  private fun plus(existing: JsonElement?, path: String): JsonArray =
    (existing as? JsonArray ?: JsonArray()).apply { if (none { it.isJsonPrimitive && it.asString == path }) add(path) }

  private fun JsonObject.child(name: String): JsonObject = get(name) as? JsonObject ?: JsonObject().also { add(name, it) }

  private fun JsonObject.text(name: String): String? = get(name)?.takeIf { it.isJsonPrimitive }?.asString

  private fun major(version: String): Int? = Regex("""\d+""").find(version)?.value?.toIntOrNull()

  private fun parse(text: String?): JsonObject? = text?.let { runCatching { JsonParser.parseString(it) }.getOrNull() as? JsonObject }

  private fun read(root: Path, name: String): String? = root.resolve(name).takeIf { it.isRegularFile() }?.let { runCatching { it.readText() }.getOrNull() }
}
