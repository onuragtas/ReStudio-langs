package dev.restudio.data.ui

import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import dev.restudio.data.schema.SchemaObjects
import dev.restudio.data.search.IndexedObject

/** The kinds of objects that the tree filter can hide. */
enum class ObjectFilter(val messageKey: String) {
  TABLES("tree.filter.tables"),
  VIEWS("tree.filter.views"),
  COLUMNS("tree.filter.columns"),
  COLLECTIONS("tree.filter.collections"),
}

/**
 * The filter of the "Databases" tree. [hidden] hides kinds of objects below the connections. A Redis connection
 * ignores [hidden] and uses its key pattern from [redisPatterns] instead. The pattern goes to `SCAN MATCH`.
 */
class TreeFilter(
  var hidden: Set<ObjectFilter> = emptySet(),
  /** The key pattern of each Redis connection, by connection id. */
  val redisPatterns: MutableMap<String, String> = HashMap(),
) {
  /** The key pattern of the Redis connection [connectionId], or an empty text for all keys. */
  fun pattern(connectionId: String): String = redisPatterns[connectionId].orEmpty()

  /** True when the tree shows [node], a child below a connection of the kind [kind]. */
  fun accepts(kind: DataKind, node: DataNode): Boolean = when (kind) {
    DataKind.REDIS, DataKind.CONSUL -> true
    else -> classify(kind, node)?.let { it !in hidden } ?: true
  }

  /**
   * True when [node] can have rows below it. A SQL table has folders below it, so it keeps its rows when the filter
   * hides the columns. A table of another source, for example Cassandra, has only the columns.
   */
  fun canExpand(kind: DataKind, node: DataNode): Boolean =
    !node.leaf && !(ObjectFilter.COLUMNS in hidden && kind !in SQL_KINDS && kind != DataKind.REDIS && (node.kind == NodeKind.TABLE || node.kind == NodeKind.VIEW))

  private fun classify(kind: DataKind, node: DataNode): ObjectFilter? = when (node.kind) {
    NodeKind.TABLE -> ObjectFilter.TABLES
    NodeKind.VIEW -> ObjectFilter.VIEWS
    NodeKind.COLUMN, NodeKind.KEY -> ObjectFilter.COLUMNS
    NodeKind.COLLECTION -> ObjectFilter.COLLECTIONS
    NodeKind.FOLDER -> when {
      // The columns folder of a SQL table. The other folders of a table show also without the columns.
      SchemaObjects.TABLE_FOLDER in node.path -> ObjectFilter.COLUMNS.takeIf { node.path[SchemaObjects.TABLE_FOLDER] == SchemaObjects.COLUMNS }
      // The "tables" and "views" folders of a SQL schema.
      kind == DataKind.KAFKA || kind == DataKind.RABBITMQ -> null
      node.path[JdbcSession.TYPE] == "TABLE" -> ObjectFilter.TABLES
      node.path[JdbcSession.TYPE] == "VIEW" -> ObjectFilter.VIEWS
      else -> null
    }
    else -> null
  }

  /** One connection in the tree of the filter text, with the objects that the text found. */
  data class FilteredConnection(val config: ConnectionConfig, val objects: List<IndexedObject>)

  companion object {
    /**
     * The connections that the filter [text] keeps: a connection with found [objects], or with the text in its name or
     * its group name. The connections keep the order of [configs].
     */
    fun filtered(text: String, configs: List<ConnectionConfig>, objects: Map<String, List<IndexedObject>>): List<FilteredConnection> =
      configs.mapNotNull { config ->
        val found = objects[config.id].orEmpty()
        val named = config.name.contains(text, ignoreCase = true) || config.group.contains(text, ignoreCase = true)
        if (found.isEmpty() && !named) null else FilteredConnection(config, found)
      }

    /** The Redis glob that finds the keys with [text] in their names. The glob characters of [text] match themselves. */
    fun redisGlob(text: String): String = "*" + text.replace(GLOB_CHARACTERS, """\\$1""") + "*"

    private val GLOB_CHARACTERS = Regex("""([*?\[\]\\])""")

    /** The kinds whose tables have the columns folder of [SchemaObjects]. */
    private val SQL_KINDS = setOf(DataKind.POSTGRESQL, DataKind.MYSQL, DataKind.SQLITE, DataKind.ORACLE, DataKind.SQLSERVER)

    /**
     * The connections in the order of the tree. The first entry has the group name "" and holds the connections
     * without a group. Then each group follows in the order of its name. The connections in each entry are in the order
     * of their names.
     */
    fun groups(configs: List<ConnectionConfig>): List<Pair<String, List<ConnectionConfig>>> {
      val byGroup = configs.groupBy { it.group.trim() }
      val names = byGroup.keys.filter { it.isNotEmpty() }.sortedBy { it.lowercase() }
      return (listOf("") + names).mapNotNull { name ->
        val list = byGroup[name] ?: return@mapNotNull if (name.isEmpty()) "" to emptyList() else null
        name to list.sortedBy { it.name.lowercase() }
      }
    }
  }
}
