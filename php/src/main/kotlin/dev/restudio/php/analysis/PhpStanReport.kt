package dev.restudio.php.analysis

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** One PHPStan error in a file. [line] starts at 1. It is 0 when PHPStan gives no line. */
data class PhpStanProblem(val line: Int, val message: String, val identifier: String?, val tip: String?)

/**
 * The output of `phpstan analyse --error-format=json`.
 *
 * [files] maps the absolute file path, as PHPStan gives it, to the errors of the file.
 * [errors] are the errors without a file, for example a bad configuration.
 */
data class PhpStanReport(val files: Map<String, List<PhpStanProblem>>, val errors: List<String>) {
  companion object {
    private val CONTEXT_SUFFIX = Regex(""" \(in context of .*\)$""")

    /**
     * Reads the JSON output of PHPStan. The result is `null` when the output has no JSON object.
     *
     * PHPStan 2.3 has two JSON shapes. The usual shape is
     * `{"totals": {...}, "files": {"<path>": {"messages": [{"message", "line", "identifier", "tip"}]}}, "errors": ["..."]}`.
     * When PHPStan finds an environment variable of an AI agent, for example `CLAUDECODE`, it writes
     * `{"tool": "phpstan", "result": "failed", "errors": <count>, "error_details": {"<path>": [{"message", "line", ...}]}}`.
     * The IDE removes these variables ([PhpStanCommand.AGENT_VARIABLES]), but the parser reads both shapes.
     *
     * For an error in a trait, PHPStan adds ` (in context of class X)` to the path. The parser removes it.
     */
    fun parse(output: String): PhpStanReport? {
      val start = output.indexOf('{')
      val end = output.lastIndexOf('}')
      if (start < 0 || end < start) return null
      val json = runCatching { JsonParser.parseString(output.substring(start, end + 1)) }.getOrNull()
      if (json == null || !json.isJsonObject) return null
      val root = json.asJsonObject
      val files = linkedMapOf<String, MutableList<PhpStanProblem>>()
      fun add(path: String, messages: JsonElement?) {
        if (messages == null || !messages.isJsonArray) return
        val list = files.getOrPut(path.replace(CONTEXT_SUFFIX, "")) { mutableListOf() }
        for (message in messages.asJsonArray) problem(message)?.let(list::add)
      }
      root.objectOrNull("files")?.entrySet()?.forEach { (path, file) -> add(path, file.objectOrNull()?.get("messages")) }
      root.objectOrNull("error_details")?.entrySet()?.forEach { (path, messages) -> add(path, messages) }
      val errors = root["errors"]?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { element -> element.stringOrNull() ?: element.objectOrNull()?.get("message")?.stringOrNull() }
        .orEmpty()
      return PhpStanReport(files, errors)
    }

    private fun problem(element: JsonElement): PhpStanProblem? {
      val obj = element.objectOrNull() ?: return null
      val message = obj["message"]?.stringOrNull() ?: return null
      val line = obj["line"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: 0
      return PhpStanProblem(line, message, obj["identifier"]?.stringOrNull(), obj["tip"]?.stringOrNull())
    }

    private fun JsonElement.objectOrNull(): JsonObject? = if (isJsonObject) asJsonObject else null

    private fun JsonObject.objectOrNull(key: String): JsonObject? = get(key)?.objectOrNull()

    private fun JsonElement.stringOrNull(): String? = if (isJsonPrimitive && asJsonPrimitive.isString) asString else null
  }
}
