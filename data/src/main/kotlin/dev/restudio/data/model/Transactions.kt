package dev.restudio.data.model

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.restudio.data.api.DataSession
import java.util.concurrent.ConcurrentHashMap

/**
 * The commit mode of each connection. In the auto-commit mode each statement commits. In the manual mode the
 * statements stay in one open transaction until the user commits or rolls back.
 *
 * The console, the data editor and the tree use the same session of a connection, so the mode is for the connection.
 * A change that the user did not commit yet is "pending".
 */
@Service(Service.Level.PROJECT)
class Transactions(private val project: Project) {
  private val manual = ConcurrentHashMap.newKeySet<String>()
  private val pending = ConcurrentHashMap.newKeySet<String>()

  /** What to do with the pending changes. */
  enum class Finish { COMMIT, ROLLBACK }

  fun isManual(id: String): Boolean = id in manual

  fun isPending(id: String): Boolean = id in pending

  /** The connections with pending changes. */
  fun pendingIds(): Set<String> = pending.toSet()

  /** Sets the mode of a new session. [DataSessions] calls it after each connect. */
  fun prepare(id: String, session: DataSession) {
    if (id in manual && !session.setAutoCommit(false)) manual -= id
  }

  /** Marks the connection as pending after a statement that changes data, when the mode is manual. */
  fun markWrite(id: String) {
    if (id in manual) pending += id
  }

  /** Marks the connection after [statements] of a console with the file [extension]. Only the writes count. */
  fun afterStatements(id: String, extension: String, statements: List<String>) {
    if (id in manual && statements.any { WriteGuard.isWrite(extension, it) }) pending += id
  }

  /**
   * Turns the manual mode on or off. Gives false when the data source has no transactions. The caller ends the
   * pending changes first: the JDBC drivers commit them when the auto-commit turns on.
   */
  suspend fun setManual(id: String, enabled: Boolean): Boolean {
    val supported = DataSessions.getInstance(project).use(id) { it.setAutoCommit(!enabled) }
    if (enabled && supported) manual += id else manual -= id
    pending -= id
    return supported
  }

  suspend fun finish(id: String, finish: Finish) {
    DataSessions.getInstance(project).use(id) { if (finish == Finish.COMMIT) it.commit() else it.rollback() }
    pending -= id
  }

  /** Forgets the pending changes of a closed session. */
  fun closed(id: String) {
    pending -= id
  }

  companion object {
    fun getInstance(project: Project): Transactions = project.service()
  }
}
