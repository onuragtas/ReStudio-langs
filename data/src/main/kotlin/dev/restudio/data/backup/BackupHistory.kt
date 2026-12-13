package dev.restudio.data.backup

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.util.xmlb.annotations.XCollection

/**
 * One backup of the history. [path] is the tree path of the backup, so a restore can go back to the same schema or
 * database. [method] is the name of the tool or [Backups.BUILT_IN].
 */
data class BackupEntry(
  val connectionId: String,
  val file: String,
  val time: Long,
  val size: Long,
  val method: String,
  val path: Map<String, String> = emptyMap(),
  val scope: String = "",
)

/**
 * The backups of each connection, and the folder or the file of the native tool of each connection. They are
 * application-wide, like the connections.
 */
@Service(Service.Level.APP)
@State(name = "ReStudioDataBackups", storages = [Storage("restudio-data-backups.xml")])
class BackupHistory : PersistentStateComponent<BackupHistory.State> {
  class State {
    @XCollection
    var entries: MutableList<String> = mutableListOf()

    var toolPaths: MutableMap<String, String> = LinkedHashMap()
  }

  private var state = State()

  override fun getState(): State = state

  override fun loadState(state: State) {
    this.state = state
  }

  /** The backups of the connection [connectionId], the newest first. */
  fun entries(connectionId: String): List<BackupEntry> = state.entries.mapNotNull { decode(it) }.filter { it.connectionId == connectionId }.sortedByDescending { it.time }

  /** Adds [entry]. Each connection keeps its newest [MAX_ENTRIES] backups in the list. */
  fun add(entry: BackupEntry) {
    state.entries.add(encode(entry))
    val old = entries(entry.connectionId).drop(MAX_ENTRIES).toSet()
    if (old.isNotEmpty()) state.entries.removeIf { decode(it) in old }
  }

  /** Removes [entry] from the list. The file stays. */
  fun remove(entry: BackupEntry) {
    state.entries.removeIf { decode(it) == entry }
  }

  /** The folder or the file of the native tool of the connection, or an empty text. */
  fun toolPath(connectionId: String): String = state.toolPaths[connectionId].orEmpty()

  fun setToolPath(connectionId: String, path: String) {
    if (path.isBlank()) state.toolPaths.remove(connectionId) else state.toolPaths[connectionId] = path.trim()
  }

  companion object {
    const val MAX_ENTRIES = 30
    private val GSON = GsonBuilder().create()

    fun getInstance(): BackupHistory = service()

    fun encode(entry: BackupEntry): String = GSON.toJson(entry)

    /** The entry of [json], or null for a text that is not an entry. */
    fun decode(json: String): BackupEntry? = runCatching {
      val tree = JsonParser.parseString(json).asJsonObject
      if (!tree.has("path")) tree.add("path", com.google.gson.JsonObject())
      if (!tree.has("scope")) tree.addProperty("scope", "")
      GSON.fromJson(tree, BackupEntry::class.java)
    }.getOrNull()
  }
}
