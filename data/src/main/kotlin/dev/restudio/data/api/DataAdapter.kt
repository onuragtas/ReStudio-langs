package dev.restudio.data.api

import dev.restudio.data.model.ConnectionConfig

/**
 * Connects to one kind of data source, for example a SQL database, Redis or MongoDB.
 *
 * The tool window, the console and the result table use only this interface. Each data source kind has one adapter.
 */
interface DataAdapter {
  /** Opens a session. The call blocks, so do not call it on the EDT. */
  fun connect(config: ConnectionConfig, password: String?): DataSession
}

/** An open connection to a data source. All calls block; do not call them on the EDT. */
interface DataSession : AutoCloseable {
  /** The children of [parent] in the tree. A null [parent] gives the top level of the connection. */
  fun children(parent: DataNode?): List<DataNode>

  /** Runs one statement or command and gives its result. */
  fun execute(text: String): QueryResult

  /**
   * Writes the changes of a result table back, in one transaction where the data source has them. Gives the number of
   * changed rows. A session without [QueryResult.Table.editTarget] results does not get this call.
   */
  fun applyEdits(target: EditTarget, edits: List<RowEdit>): Int = throw UnsupportedOperationException()

  /** The console text that shows the first rows of [node], or null if the node has no rows. */
  fun previewQuery(node: DataNode): String?

  /** The console file extension, for the syntax highlighting. */
  val consoleExtension: String

  /** The names for the console completion. The call can take some time on a large schema. */
  fun completionModel(): CompletionModel = CompletionModel()
}

enum class NodeKind { DATABASE, SCHEMA, FOLDER, TABLE, VIEW, COLUMN, KEY, COLLECTION, OTHER }

/**
 * One node of the tree below a connection.
 *
 * The adapter puts the data that it needs to find the children into [path], for example the catalog and the schema.
 */
data class DataNode(
  val kind: NodeKind,
  val name: String,
  val path: Map<String, String> = emptyMap(),
  val detail: String? = null,
  val leaf: Boolean = false,
)

sealed interface QueryResult {
  val millis: Long

  /** A result with rows. [truncated] is true when the data source has more rows than [rows]. */
  data class Table(
    val columns: List<String>,
    val rows: List<List<String?>>,
    val truncated: Boolean,
    override val millis: Long,
    /** The source of the rows, when the console can change them. Null for a result that cannot be changed, for example a join. */
    val editTarget: EditTarget? = null,
  ) : QueryResult

  /** A result without rows, for example "3 rows updated". */
  data class Message(val text: String, override val millis: Long) : QueryResult
}

/**
 * The names that the console completion offers for one connection.
 *
 * A SQL session gives its tables and columns. Redis and MongoDB give their command and collection names.
 */
data class CompletionModel(
  val tables: List<TableInfo> = emptyList(),
  /** The names that the console offers everywhere, for example SQL keywords or Redis commands. */
  val keywords: List<String> = emptyList(),
) {
  data class TableInfo(val schema: String?, val name: String, val columns: List<String>, val isView: Boolean = false)
}

/**
 * The table or collection of a result, with the columns that identify a row.
 *
 * [handle] holds what the session needs to write, for example the qualified table name.
 */
data class EditTarget(val keyColumns: List<String>, val editableColumns: Set<String>, val handle: Map<String, String>)

/** One change of a result row. [key] has the values of [EditTarget.keyColumns] as the database gave them. */
sealed interface RowEdit {
  val key: Map<String, String?>

  /** [changes] maps a column to its new value; null is the database null. */
  data class Update(override val key: Map<String, String?>, val changes: Map<String, String?>) : RowEdit
  data class Delete(override val key: Map<String, String?>) : RowEdit
}
