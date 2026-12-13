package dev.restudio.data.grid

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.intellij.ide.util.PropertiesComponent
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.Relation

/**
 * The virtual foreign keys of each connection: keys that the user defined and the database does not have. The grid
 * navigates with them as with real keys. The IDE keeps them after a restart.
 */
object VirtualRelations {
  private data class Stored(
    val fromName: String = "",
    val fromPath: Map<String, String> = emptyMap(),
    val fromColumns: List<String> = emptyList(),
    val toName: String = "",
    val toPath: Map<String, String> = emptyMap(),
    val toColumns: List<String> = emptyList(),
  )

  private val gson = Gson()
  private val listType = object : TypeToken<List<Stored>>() {}.type

  private fun key(connectionId: String) = "restudio.data.virtual.fk.$connectionId"

  private fun load(connectionId: String): List<Stored> =
    PropertiesComponent.getInstance().getValue(key(connectionId))?.let { runCatching { gson.fromJson<List<Stored>>(it, listType) }.getOrNull() }.orEmpty()

  /** All virtual keys of the connection. */
  fun all(connectionId: String): List<Relation> = load(connectionId).map { stored ->
    Relation(
      "virtual: ${stored.fromName} -> ${stored.toName}",
      DataNode(NodeKind.TABLE, stored.fromName, stored.fromPath), stored.fromColumns,
      DataNode(NodeKind.TABLE, stored.toName, stored.toPath), stored.toColumns,
      virtual = true,
    )
  }

  /** The virtual keys from or to [node]. */
  fun of(connectionId: String, node: DataNode?): List<Relation> {
    if (node == null) return emptyList()
    return all(connectionId).filter { it.from.path == node.path || it.to.path == node.path }
  }

  fun add(connectionId: String, relation: Relation) {
    val list = load(connectionId) + Stored(relation.from.name, relation.from.path, relation.fromColumns, relation.to.name, relation.to.path, relation.toColumns)
    PropertiesComponent.getInstance().setValue(key(connectionId), gson.toJson(list.distinct()))
  }

  /** Removes the virtual keys from [node]. */
  fun removeFrom(connectionId: String, node: DataNode) {
    val list = load(connectionId).filterNot { it.fromPath == node.path }
    PropertiesComponent.getInstance().setValue(key(connectionId), gson.toJson(list).takeIf { list.isNotEmpty() })
  }

  /**
   * The node of the table [name] in the same schema as [node]. The SQL adapters keep the table name under the path key
   * `table`.
   */
  fun sibling(node: DataNode, name: String): DataNode = DataNode(NodeKind.TABLE, name, node.path + ("table" to name) + ("type" to "TABLE"))
}
