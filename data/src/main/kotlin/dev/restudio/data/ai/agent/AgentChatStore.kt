package dev.restudio.data.ai.agent

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.nameWithoutExtension

/** One part of the chat as the panel shows it. [link] is a file path for a part that opens a file. */
data class AgentTranscriptPart(val style: String, val text: String, val link: String? = null)

/** A saved chat: the messages for the model, the transcript for the panel and the attached files. */
data class AgentSavedChat(
  val id: String,
  val title: String,
  val created: Long,
  val updated: Long,
  val messages: List<AgentMessage>,
  val transcript: List<AgentTranscriptPart>,
  val attached: List<String> = emptyList(),
  /** The model calls, the tokens and the cost of the chat. */
  val usage: AgentUsageTotals = AgentUsageTotals(),
  /** The files that the agent changed in the chat. */
  val files: List<AgentFileChange> = emptyList(),
)

/** The chats of one project, one JSON file for each chat in [folder]. */
class AgentChatStore(private val folder: Path) {
  fun save(chat: AgentSavedChat) {
    Files.createDirectories(folder)
    val file = folder.resolve(chat.id + ".json")
    val temporary = Files.createTempFile(folder, chat.id, ".tmp")
    Files.writeString(temporary, GSON.toJson(toJson(chat)))
    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
  }

  fun load(id: String): AgentSavedChat? {
    val file = folder.resolve("$id.json")
    if (!file.isRegularFile()) return null
    return runCatching { fromJson(JsonParser.parseString(Files.readString(file)).asJsonObject) }.getOrNull()
  }

  /** The saved chats, the last changed first. */
  fun list(): List<AgentSavedChat> {
    if (!Files.isDirectory(folder)) return emptyList()
    return folder.listDirectoryEntries().filter { it.extension == "json" }.mapNotNull { load(it.nameWithoutExtension) }.sortedByDescending { it.updated }
  }

  fun delete(id: String) {
    Files.deleteIfExists(folder.resolve("$id.json"))
  }

  companion object {
    private val GSON = GsonBuilder().disableHtmlEscaping().create()

    /** The title of a chat: the start of the first task. */
    fun title(task: String): String {
      val line = task.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
      return if (line.length > 60) line.take(60) + "…" else line
    }

    fun toJson(chat: AgentSavedChat) = JsonObject().apply {
      addProperty("version", 1)
      addProperty("id", chat.id)
      addProperty("title", chat.title)
      addProperty("created", chat.created)
      addProperty("updated", chat.updated)
      add("messages", JsonArray().apply {
        chat.messages.forEach { message ->
          add(JsonObject().apply {
            addProperty("role", message.role.name)
            addProperty("text", message.text)
            if (message.calls.isNotEmpty()) add("calls", JsonArray().apply {
              message.calls.forEach { call ->
                add(JsonObject().apply {
                  addProperty("id", call.id)
                  addProperty("name", call.name)
                  addProperty("arguments", call.arguments)
                })
              }
            })
            message.callId?.let { addProperty("callId", it) }
            message.toolName?.let { addProperty("toolName", it) }
          })
        }
      })
      add("transcript", JsonArray().apply {
        chat.transcript.forEach { part ->
          add(JsonObject().apply {
            addProperty("style", part.style)
            addProperty("text", part.text)
            part.link?.let { addProperty("link", it) }
          })
        }
      })
      add("attached", JsonArray().apply { chat.attached.forEach(::add) })
      add("usage", chat.usage.toJson())
      add("files", JsonArray().apply {
        chat.files.forEach { change ->
          add(JsonObject().apply {
            addProperty("path", change.path)
            addProperty("added", change.added)
            addProperty("removed", change.removed)
            addProperty("created", change.created)
          })
        }
      })
    }

    fun fromJson(json: JsonObject): AgentSavedChat {
      fun JsonObject.text(name: String): String? = get(name)?.takeUnless { it.isJsonNull }?.asString
      val messages = json.getAsJsonArray("messages")?.map { element ->
        val message = element.asJsonObject
        AgentMessage(
          AgentRole.valueOf(message.text("role") ?: "USER"),
          message.text("text").orEmpty(),
          message.getAsJsonArray("calls")?.map { call ->
            val value = call.asJsonObject
            AgentToolCall(value.text("id").orEmpty(), value.text("name").orEmpty(), value.text("arguments").orEmpty())
          } ?: emptyList(),
          message.text("callId"),
          message.text("toolName"),
        )
      } ?: emptyList()
      val transcript = json.getAsJsonArray("transcript")?.map { element ->
        val part = element.asJsonObject
        AgentTranscriptPart(part.text("style") ?: "ANSWER", part.text("text").orEmpty(), part.text("link"))
      } ?: emptyList()
      return AgentSavedChat(
        json.text("id").orEmpty(),
        json.text("title").orEmpty(),
        json.get("created")?.asLong ?: 0,
        json.get("updated")?.asLong ?: 0,
        messages,
        transcript,
        json.getAsJsonArray("attached")?.map { it.asString } ?: emptyList(),
        AgentUsageTotals.fromJson(json.get("usage")?.takeIf { it.isJsonObject }?.asJsonObject),
        json.getAsJsonArray("files")?.mapNotNull { element ->
          val change = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
          AgentFileChange(change.text("path") ?: return@mapNotNull null, change.get("added")?.asInt ?: 0, change.get("removed")?.asInt ?: 0,
                          change.get("created")?.asBoolean == true)
        } ?: emptyList(),
      )
    }
  }
}
