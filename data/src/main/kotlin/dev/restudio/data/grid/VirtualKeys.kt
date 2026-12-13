package dev.restudio.data.grid

import com.intellij.ide.util.PropertiesComponent
import dev.restudio.data.api.DataNode

/**
 * The virtual keys: for a table without a primary key, the columns that identify a row. The user selects them, and the
 * data editor can then change the rows. The IDE keeps them after a restart.
 *
 * A key that is not unique does no harm: a change that does not match exactly one row is an error, and nothing changes.
 */
object VirtualKeys {
  private fun key(connectionId: String, node: DataNode): String =
    "restudio.data.virtual.key.$connectionId." + node.path.toSortedMap().entries.joinToString("/") { "${it.key}=${it.value}" }

  /** The key columns of [node], or an empty list. */
  fun get(connectionId: String, node: DataNode): List<String> =
    PropertiesComponent.getInstance().getList(key(connectionId, node)).orEmpty()

  /** Sets the key columns of [node]. An empty list removes the key. */
  fun set(connectionId: String, node: DataNode, columns: List<String>) {
    PropertiesComponent.getInstance().setList(key(connectionId, node), columns.ifEmpty { null })
  }
}
