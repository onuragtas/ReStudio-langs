package dev.restudio.data.api

import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.types.ColumnType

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

  /**
   * The children of [parent] that match the key [pattern] of the tree filter. Only Redis uses the pattern: it goes to
   * `SCAN MATCH`. An empty pattern gives all the children.
   */
  fun children(parent: DataNode?, pattern: String): List<DataNode> = children(parent)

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

  /**
   * The query of one page of the rows of [node] for the data editor, or null when the session has no data editor for
   * the node. [where] and [orderBy] are the SQL text that the user typed, without the keywords; an empty text is no
   * filter or no order.
   */
  fun pageQuery(node: DataNode, where: String, orderBy: String, limit: Int, offset: Long): String? = null

  /** The query that counts the rows of [node] with the filter [where], or null. */
  fun countQuery(node: DataNode, where: String): String? = null

  /**
   * Runs one command with its arguments as they are, without the text parser of [execute]. An argument is a [String] or
   * a [ByteArray]. The reply keeps the bytes of a value ([ByteArray]), so a binary value is not changed. The argument
   * at [keyIndex] is the key: a cluster sends the command to the node of that key. Only Redis has commands.
   */
  fun command(args: List<Any>, keyIndex: Int = 1): Any? = throw UnsupportedOperationException()

  /**
   * True while the connection to the server works. A server closes an idle connection after its timeout, and a network
   * change breaks it. The check takes a few seconds at most. A session that connects again by itself gives true.
   */
  fun isAlive(): Boolean = true

  /**
   * Stops the statement that runs now. Another thread calls it, while [execute] blocks. A session that cannot stop a
   * statement does nothing.
   */
  fun cancel() = Unit

  /**
   * Makes the server stop a statement after [seconds]; 0 means no limit. The limit holds for the next statements of the
   * session. A session that cannot set it does nothing.
   */
  fun setStatementTimeout(seconds: Int) = Unit

  /**
   * Turns the automatic commit after each statement on or off. Gives false when the data source has no transactions.
   * Then [commit] and [rollback] do nothing.
   */
  fun setAutoCommit(enabled: Boolean): Boolean = false

  fun commit() = Unit

  fun rollback() = Unit

  /** True while each statement commits by itself. A data source without transactions always gives true. */
  fun isAutoCommit(): Boolean = true

  /** The quoting of names and texts for the SQL that the data grid writes, or null for a source without SQL. */
  fun sqlStyle(): SqlStyle? = null

  /** The table node of [target], or null. The data grid finds the relations of a console result with it. */
  fun tableNode(target: EditTarget): DataNode? = null

  /**
   * The edit target of the rows of [node] with the columns [keys] as the key, for a table without a primary key. Null
   * when the session cannot change the rows, or when a key column is not in [columns].
   */
  fun editTarget(node: DataNode, columns: List<String>, keys: List<String>): EditTarget? = null

  /** The foreign keys from the table [node] to other tables, and from other tables to it. */
  fun relations(node: DataNode): List<Relation> = emptyList()

  /** The query of the first [limit] distinct values of [column] in [node] with the filter [where], or null. */
  fun distinctQuery(node: DataNode, column: String, where: String, limit: Int): String? = null

  /**
   * The plan of the statement [text], or null when the session cannot show a plan. With [analyze], the data source runs
   * the statement and gives the real times. The session then rolls back the changes of the statement.
   */
  fun explain(text: String, analyze: Boolean): PlanNode? = null
}

/**
 * One step of a query plan. [cost] and [actualMillis] include the steps below, as the databases give them.
 * A null value is a value that the database did not give.
 */
data class PlanNode(
  val operation: String,
  val detail: String = "",
  val cost: Double? = null,
  val rows: Double? = null,
  val actualRows: Double? = null,
  val actualMillis: Double? = null,
  val children: List<PlanNode> = emptyList(),
)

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
  /** The comment of the object in the database, for example a table comment. The tree shows it as a tooltip. */
  val comment: String? = null,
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
  /** The foreign keys between the tables. The completion after `JOIN` makes the join conditions from them. */
  val foreignKeys: List<ForeignKey> = emptyList(),
) {
  data class TableInfo(val schema: String?, val name: String, val columns: List<String>, val isView: Boolean = false)

  /** The columns [fromColumns] of [fromTable] point to the columns [toColumns] of [toTable], in the same order. */
  data class ForeignKey(
    val fromSchema: String?,
    val fromTable: String,
    val fromColumns: List<String>,
    val toSchema: String?,
    val toTable: String,
    val toColumns: List<String>,
  )
}

/**
 * The table or collection of a result, with the columns that identify a row.
 *
 * [handle] holds what the session needs to write, for example the qualified table name.
 */
data class EditTarget(
  val keyColumns: List<String>,
  val editableColumns: Set<String>,
  val handle: Map<String, String>,
  /** True when the session can add rows ([RowEdit.Insert]). The new row can set the key columns too. */
  val canInsert: Boolean = false,
  /** The types of the columns by name. A source without column types gives none, and then nothing checks the values. */
  val types: Map<String, ColumnType> = emptyMap(),
  /**
   * The type of each cell, in the order of the rows and the columns of the result. Only a source without a fixed type for a
   * column gives it, for example MongoDB. The [types] are then for a new row.
   */
  val rowTypes: List<List<ColumnType?>> = emptyList(),
)

/** One change of a result row. [key] has the values of [EditTarget.keyColumns] as the database gave them. */
sealed interface RowEdit {
  val key: Map<String, String?>

  /** The types of the cells in the key and in the changes, when the result has [EditTarget.rowTypes]. */
  val types: Map<String, ColumnType> get() = emptyMap()

  /** [changes] maps a column to its new value; null is the database null. */
  data class Update(
    override val key: Map<String, String?>,
    val changes: Map<String, String?>,
    override val types: Map<String, ColumnType> = emptyMap(),
  ) : RowEdit

  data class Delete(override val key: Map<String, String?>, override val types: Map<String, ColumnType> = emptyMap()) : RowEdit

  /** A new row. [values] has only the columns that the user set; the other columns get their default. */
  data class Insert(val values: Map<String, String?>) : RowEdit {
    override val key: Map<String, String?> get() = emptyMap()
  }
}
