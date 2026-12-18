package dev.restudio.data.ai.mcp

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.extensions.ExtensionPointName

/**
 * More tools for the MCP server, for sources that are not connections, such as Kubernetes or GitLab. A provider in
 * an optional dependency adds tools only when that plugin is on.
 */
interface McpToolProvider {
  /** The names of the tools of this provider. */
  val names: Set<String>

  /** The tool definitions: each has `name`, `description` and `inputSchema`. */
  fun definitions(): List<JsonObject>

  /** Runs the tool [name]. A wrong argument or a refused call throws [McpToolError] with a message for the agent. */
  fun call(name: String, arguments: JsonObject): JsonElement

  companion object {
    val EP: ExtensionPointName<McpToolProvider> = ExtensionPointName.create("dev.restudio.data.mcpToolProvider")

    fun all(): List<McpToolProvider> = runCatching { EP.extensionList }.getOrDefault(emptyList())

    fun tool(name: String, description: String, properties: JsonObject, vararg required: String): JsonObject = JsonObject().apply {
      addProperty("name", name)
      addProperty("description", description)
      add("inputSchema", JsonObject().apply {
        addProperty("type", "object")
        add("properties", properties)
        add("required", com.google.gson.JsonArray().apply { required.forEach(::add) })
        addProperty("additionalProperties", false)
      })
    }

    fun props(vararg entries: Pair<String, JsonObject>) = JsonObject().apply { entries.forEach { (name, schema) -> add(name, schema) } }

    fun schema(type: String, description: String) = JsonObject().apply {
      addProperty("type", type)
      addProperty("description", description)
    }

    fun text(arguments: JsonObject, name: String): String? =
      arguments.get(name)?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() }
  }
}
