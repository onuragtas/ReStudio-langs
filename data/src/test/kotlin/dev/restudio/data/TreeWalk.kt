package dev.restudio.data

import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import junit.framework.TestCase.assertTrue
import junit.framework.TestCase.fail

/**
 * Opens the whole tree of a session like a user, and runs the preview of each table, view, collection and key.
 *
 * The other checks look only at the objects that a test makes. This walk also reaches the system schemas, the system
 * collections and the internal topics, where a quoting or a type filter can fail.
 */
object TreeWalk {
  /**
   * Walks the tree and fails with all the errors at once. A level opens at most [perLevel] nodes, so a large system
   * schema stays fast. [mustHaveRows] names the folders that must not be empty, as "schema/folder".
   */
  fun check(session: DataSession, perLevel: Int = 12, maxDepth: Int = 5, mustHaveRows: Set<String> = emptySet()) {
    val errors = mutableListOf<String>()
    val empty = mutableSetOf<String>()
    var previews = 0
    fun walk(parent: DataNode?, trail: List<String>, depth: Int) {
      if (depth > maxDepth) return
      val children = try {
        session.children(parent)
      }
      catch (e: Exception) {
        errors += "children of ${trail.joinToString("/")}: ${e.message}"
        return
      }
      if (children.isEmpty()) empty += trail.joinToString("/")
      for (child in children.take(perLevel)) {
        val path = trail + child.name
        val query = try {
          session.previewQuery(child)
        }
        catch (e: Exception) {
          errors += "preview query of ${path.joinToString("/")}: ${e.message}"
          null
        }
        if (query != null && child.kind in PREVIEW_KINDS) {
          previews++
          try {
            val result = session.execute(query)
            if (result !is QueryResult.Table && child.kind != NodeKind.KEY) errors += "preview of ${path.joinToString("/")} gave no table: $result"
          }
          catch (e: Exception) {
            // A server can refuse a system object to every user, for example config.system.sessions of MongoDB. The console
            // then shows the message of the server, which is the right result.
            if (PERMISSION.containsMatchIn(e.message.orEmpty())) continue
            errors += "preview of ${path.joinToString("/")} ($query): ${e.message}"
          }
        }
        if (!child.leaf && child.kind != NodeKind.COLUMN) walk(child, path, depth + 1)
      }
    }
    walk(null, emptyList(), 0)
    val missing = mustHaveRows.filter { it in empty }
    if (errors.isNotEmpty() || missing.isNotEmpty()) {
      fail((errors + missing.map { "the folder $it is empty" }).joinToString("\n"))
    }
    assertTrue("The walk ran no preview", previews > 0)
  }

  private val PERMISSION = Regex("(?i)not authorized|unauthorized|permission denied|insufficient privileges")

  private val PREVIEW_KINDS = setOf(NodeKind.TABLE, NodeKind.VIEW, NodeKind.COLLECTION, NodeKind.KEY)
}
