package dev.restudio.data.grid

import com.intellij.ide.util.PropertiesComponent
import dev.restudio.data.api.DataNode

/**
 * The recent WHERE filters of each table, newest first. The data editor adds a filter after it loads rows with it.
 * The IDE keeps the list after a restart.
 */
object FilterHistory {
  private const val MAX = 20

  private fun key(connectionId: String, node: DataNode): String =
    "restudio.data.filters.$connectionId." + node.path.toSortedMap().entries.joinToString("/") { "${it.key}=${it.value}" }

  fun get(connectionId: String, node: DataNode): List<String> =
    PropertiesComponent.getInstance().getList(key(connectionId, node)).orEmpty()

  fun add(connectionId: String, node: DataNode, where: String) {
    val text = where.trim()
    if (text.isEmpty()) return
    val list = listOf(text) + get(connectionId, node).filter { it != text }
    PropertiesComponent.getInstance().setList(key(connectionId, node), list.take(MAX))
  }

  fun clear(connectionId: String, node: DataNode) {
    PropertiesComponent.getInstance().setList(key(connectionId, node), null)
  }
}
