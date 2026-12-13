package dev.restudio.data.transfer

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.util.xmlb.annotations.XCollection

/** What a transfer does with the rows of a target table that has rows already. */
enum class LoadMode {
  /** Adds the rows. A row with a key that the table has already fails. */
  APPEND,

  /** Deletes all rows of the target table first. */
  TRUNCATE,

  /** Adds a new row, and changes the row with the same primary key. */
  UPSERT,
}

/** What a transfer does with the rows of one table after an error. */
enum class ErrorMode {
  /** Undoes the rows of the table, and drops a table that the transfer made. */
  ROLLBACK,

  /** Keeps the rows that the transfer wrote before the error. */
  KEEP,
}

/**
 * The settings of one transfer from the connection [sourceId] to the connection [targetId].
 *
 * For SQL, [sourcePath] and [targetPath] are the tree paths of a schema or a database. For MongoDB, they hold the
 * database. For Redis, they can hold the number of the database ([dev.restudio.data.redis.RedisSession.DB]).
 * [objects] are the names of the tables, the collections or the Redis keys. An empty list is all the tables or all the
 * collections, or the keys of [pattern] for Redis.
 */
data class TransferSpec(
  val sourceId: String,
  val targetId: String,
  val sourcePath: Map<String, String> = emptyMap(),
  val targetPath: Map<String, String> = emptyMap(),
  val objects: List<String> = emptyList(),
  /** The Redis key pattern (`SCAN MATCH`), when [objects] is empty. */
  val pattern: String = "",
  /** Makes a target table or collection that does not exist. */
  val createTables: Boolean = true,
  /** Drops a target table or collection that exists, and makes it again. */
  val dropExisting: Boolean = false,
  val mode: LoadMode = LoadMode.APPEND,
  val batchSize: Int = DEFAULT_BATCH,
  val onError: ErrorMode = ErrorMode.ROLLBACK,
  /** Redis: replaces a target key that exists. Without it, such a key is skipped. */
  val replace: Boolean = false,
  /** Redis: deletes each source key after its copy. */
  val move: Boolean = false,
  /** Redis: the new name of the key, when the transfer copies one key. Empty keeps the name. */
  val newName: String = "",
) {
  companion object {
    const val DEFAULT_BATCH = 1000
  }
}

/** The result of one table, collection or key group of a transfer. [error] is null when the copy worked. */
data class TransferItem(val name: String, val rows: Long, val error: String? = null, val skipped: Long = 0)

data class TransferSummary(val items: List<TransferItem>, val cancelled: Boolean = false, val warnings: List<String> = emptyList()) {
  val rows: Long get() = items.sumOf { it.rows }
  val failed: List<TransferItem> get() = items.filter { it.error != null }
}

/** Gets the progress of a transfer and tells it to stop. The calls come from the thread of the transfer. */
interface TransferMonitor {
  /** The transfer starts the item [name], the item [index] (from 0) of [count]. */
  fun item(name: String, index: Int, count: Int) = Unit

  /** The item has [done] rows of about [total] rows. [total] is -1 when it is not known. */
  fun rows(done: Long, total: Long) = Unit

  val cancelled: Boolean get() = false

  companion object {
    val NONE: TransferMonitor = object : TransferMonitor {}
  }
}

/** The error of a transfer that the user stopped. */
class TransferCancelledException : RuntimeException("Cancelled")

/** A transfer with a name, which the user can run again from the "Transfer Tasks" list. */
data class SavedTransfer(val name: String, val spec: TransferSpec)

/** The saved transfers. They are application-wide, like the connections. Each one is a JSON text in the settings. */
@Service(Service.Level.APP)
@State(name = "ReStudioDataTransfers", storages = [Storage("restudio-data-transfers.xml")])
class TransferTasks : PersistentStateComponent<TransferTasks.State> {
  class State {
    @XCollection
    var tasks: MutableList<String> = mutableListOf()
  }

  private var state = State()

  override fun getState(): State = state

  override fun loadState(state: State) {
    this.state = state
  }

  val all: List<SavedTransfer> get() = state.tasks.mapNotNull { decode(it) }

  /** Adds [task], or replaces the task with the same name. */
  fun save(task: SavedTransfer) {
    state.tasks.removeIf { decode(it)?.name == task.name }
    state.tasks.add(encode(task))
  }

  fun remove(name: String) {
    state.tasks.removeIf { decode(it)?.name == name }
  }

  companion object {
    private val GSON = GsonBuilder().create()

    fun getInstance(): TransferTasks = service()

    fun encode(task: SavedTransfer): String = GSON.toJson(task)

    /**
     * The task of [json], or null for a text that is not a task. Gson does not use the defaults of a Kotlin class, so
     * the fields of the text go over the fields of a default spec. A task of an older version then gets the new
     * defaults.
     */
    fun decode(json: String): SavedTransfer? = runCatching {
      val task = JsonParser.parseString(json).asJsonObject
      val spec = GSON.toJsonTree(TransferSpec("", "")).asJsonObject
      task.getAsJsonObject("spec").entrySet().forEach { (key, value) -> spec.add(key, value) }
      SavedTransfer(task.get("name").asString, GSON.fromJson(spec, TransferSpec::class.java))
    }.getOrNull()
  }
}
