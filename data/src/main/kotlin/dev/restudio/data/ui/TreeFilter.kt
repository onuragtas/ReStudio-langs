package dev.restudio.data.ui

import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind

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
    DataKind.REDIS -> true
    else -> classify(kind, node)?.let { it !in hidden } ?: true
  }

  /** True when [node] can have rows below it. A table has no rows when the filter hides the columns. */
  fun canExpand(kind: DataKind, node: DataNode): Boolean =
    !node.leaf && !(ObjectFilter.COLUMNS in hidden && kind != DataKind.REDIS && (node.kind == NodeKind.TABLE || node.kind == NodeKind.VIEW))

  private fun classify(kind: DataKind, node: DataNode): ObjectFilter? = when (node.kind) {
    NodeKind.TABLE -> ObjectFilter.TABLES
    NodeKind.VIEW -> ObjectFilter.VIEWS
    NodeKind.COLUMN, NodeKind.KEY -> ObjectFilter.COLUMNS
    NodeKind.COLLECTION -> ObjectFilter.COLLECTIONS
    // The "tables" and "views" folders of a SQL schema.
    NodeKind.FOLDER -> when (node.path[JdbcSession.TYPE]?.takeIf { kind != DataKind.KAFKA }) {
      "TABLE" -> ObjectFilter.TABLES
      "VIEW" -> ObjectFilter.VIEWS
      else -> null
    }
    else -> null
  }

  companion object {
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
