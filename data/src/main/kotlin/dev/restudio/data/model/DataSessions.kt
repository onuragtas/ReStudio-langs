package dev.restudio.data.model

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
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

  fun isConnected(id: String): Boolean = sessions.containsKey(id)

  /** Runs [block] with the session of the connection [id] on a background thread. It connects first if necessary. */
  suspend fun <T> use(id: String, block: (DataSession) -> T): T {
    val lock = locks.computeIfAbsent(id) { Mutex() }
    return lock.withLock {
      withContext(Dispatchers.IO) {
        val session = sessions[id] ?: logged(id).also { sessions[id] = it }
        block(session)
      }
    }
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

    fun getInstance(project: Project): DataSessions = project.service()
  }
}
