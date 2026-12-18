package dev.restudio.data.model

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataSession
import dev.restudio.data.completion.DataCompletionCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * The open sessions of a project, one for each connection.
 *
 * A JDBC connection is not thread-safe. Thus [use] lets only one call at a time use a session.
 */
@Service(Service.Level.PROJECT)
class DataSessions(private val project: Project, val scope: CoroutineScope) : Disposable {
  private val sessions = ConcurrentHashMap<String, DataSession>()
  private val locks = ConcurrentHashMap<String, Mutex>()

  /** A session idle for this time is checked before its next call. A test sets a shorter time. */
  internal var idleCheckMillis = IDLE_CHECK_MILLIS

  /** The end of the last call of each session, for the check of an idle session. */
  private val lastUse = ConcurrentHashMap<String, Long>()

  fun isConnected(id: String): Boolean = sessions.containsKey(id)

  /**
   * Runs [block] with the session of the connection [id] on a background thread. It connects first if necessary.
   *
   * A server closes an idle connection after its timeout. Thus a session that was idle for [idleCheckMillis] is checked
   * first, and a dead session connects again. When the server closed the connection before the call, the call runs
   * again on a new session. A call that fails while the connection breaks does not run again, because the server could
   * have done its change. The next call then connects again.
   */
  suspend fun <T> use(id: String, block: (DataSession) -> T): T {
    val lock = locks.computeIfAbsent(id) { Mutex() }
    return lock.withLock {
      withContext(Dispatchers.IO) {
        try {
          val session = sessions[id]?.takeIf { alive(id, it) } ?: logged(id).also { sessions[id] = it }
          try {
            block(session)
          }
          catch (e: Exception) {
            if (!ConnectionErrors.isLost(e) || session.isAlive()) throw e
            val hadChanges = Transactions.getInstance(project).isPending(id)
            drop(id, session)
            if (hadChanges) throw ConnectionErrors.LostException(DataBundle.message("connection.lost.transaction"), e)
            if (!ConnectionErrors.isClosedBefore(e)) throw ConnectionErrors.LostException(DataBundle.message("connection.lost"), e)
            block(logged(id).also { sessions[id] = it })
          }
        }
        finally {
          lastUse[id] = System.currentTimeMillis()
        }
      }
    }
  }

  /** True when [session] works. A session in use a short time ago is not checked again. A dead session closes. */
  private fun alive(id: String, session: DataSession): Boolean {
    val last = lastUse[id] ?: 0L
    if (System.currentTimeMillis() - last < idleCheckMillis) return true
    if (session.isAlive()) return true
    LOG.info("The session of $id is dead. It connects again.")
    val hadChanges = Transactions.getInstance(project).isPending(id)
    drop(id, session)
    if (hadChanges) throw ConnectionErrors.LostException(DataBundle.message("connection.lost.transaction"), null)
    return false
  }

  /** Closes a dead session and forgets it. The next call connects again. */
  private fun drop(id: String, session: DataSession) {
    sessions.remove(id, session)
    session.closeQuietly()
    Transactions.getInstance(project).closed(id)
    DataCompletionCache.getInstance(project).invalidate(id)
    dev.restudio.data.log.QueryLog.getInstance(project).lost(id)
  }

  /** Opens the session of [id] and writes the result into the query log. */
  private fun logged(id: String): DataSession {
    val result = runCatching { open(id) }
    dev.restudio.data.log.QueryLog.getInstance(project).connected(id, result.exceptionOrNull())
    return result.getOrThrow()
  }

  private fun open(id: String): DataSession {
    val config = DataConnections.getInstance().find(id) ?: error("No connection with the id $id")
    return DataConnector.connect(config, DataPasswords.get(id), DataPasswords.getSsh(id))
      .also { Transactions.getInstance(project).prepare(id, it) }
      // The server stops a long statement too. The console also stops it by a cancel.
      .also { session -> config.queryTimeout.takeIf { it > 0 }?.let(session::setStatementTimeout) }
  }

  /**
   * Stops the statement that the session of [id] runs now. It does not wait for the lock of [use], because the
   * running statement holds it. The cancel runs on a background thread.
   */
  fun cancel(id: String) {
    val session = sessions[id] ?: return
    scope.launch(Dispatchers.IO) {
      try {
        session.cancel()
      }
      catch (e: Exception) {
        LOG.info("Cannot cancel the statement", e)
      }
    }
  }

  /** Closes the session of [id]. The next [use] connects again. */
  suspend fun disconnect(id: String) {
    DataCompletionCache.getInstance(project).invalidate(id)
    val lock = locks.computeIfAbsent(id) { Mutex() }
    lock.withLock {
      withContext(Dispatchers.IO) { sessions.remove(id)?.closeQuietly() }
      Transactions.getInstance(project).closed(id)
    }
  }

  override fun dispose() {
    sessions.values.forEach { it.closeQuietly() }
    sessions.clear()
  }

  private fun DataSession.closeQuietly() {
    try {
      close()
    }
    catch (e: Exception) {
      LOG.info("Cannot close the session", e)
    }
  }

  companion object {
    private val LOG = logger<DataSessions>()

    /** A session idle for this time is checked before its next call. */
    const val IDLE_CHECK_MILLIS = 30_000L

    fun getInstance(project: Project): DataSessions = project.service()
  }
}
