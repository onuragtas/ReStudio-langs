package dev.restudio.data.ui

import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.kafka.KafkaSession
import dev.restudio.data.redis.RedisSession

/**
 * The object of an open editor, and the way to its row in the "Databases" tree.
 *
 * The path of [node] can have other entries than the path of the row. For example, a foreign key gives the catalog of
 * a PostgreSQL table, and the tree does not. Thus the entries of the row decide.
 */
internal class TreeTarget(private val node: DataNode) {
  /** True when [row] is the row of the object. */
  fun isAt(row: DataNode): Boolean = agrees(row) && row.kind == node.kind &&
                                     (if (KEY in node.path) row.path[KEY] == node.path[KEY] else row.name == node.name)

  /** True when the object is below [row]. */
  fun isBelow(row: DataNode): Boolean {
    if (row.kind != NodeKind.DATABASE && row.kind != NodeKind.SCHEMA && row.kind != NodeKind.FOLDER || !agrees(row)) return false
    val prefix = row.path[RedisSession.PREFIX]
    val type = row.path[JdbcSession.TYPE]
    val folder = row.path[KafkaSession.FOLDER]
    return when {
      prefix != null -> node.path[KEY]?.startsWith(prefix) == true
      folder != null -> (if (folder == KafkaSession.TOPICS) KafkaSession.TOPIC else KafkaSession.GROUP) in node.path
      type != null -> type == if (node.kind == NodeKind.VIEW) "VIEW" else "TABLE"
      else -> true
    }
  }

  private fun agrees(row: DataNode): Boolean = row.path.all { (name, value) ->
    val own = node.path[name]
    // A key of the connection database has no database number.
    name in ROW_ONLY || own == value || name == RedisSession.DB && own == null && RedisSession.DEFAULT in row.path
  }

  companion object {
    private const val KEY = RedisSession.KEY

    /** The entries that only tell the tree how to load the rows below. */
    private val ROW_ONLY = setOf(JdbcSession.TYPE, RedisSession.DEFAULT, RedisSession.PREFIX, KafkaSession.FOLDER)
  }
}
