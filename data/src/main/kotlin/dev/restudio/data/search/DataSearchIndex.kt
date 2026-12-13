package dev.restudio.data.search

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import dev.restudio.data.api.DataSession
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataSessions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * The search indexes of the connections, for the "Database" tab of Search Everywhere.
 *
 * Each connection has one index file in the system directory of the IDE. A search reads only the indexes, never the
 * database, so a closed connection gives results too. The tree builds the index again when a connection loads and the
 * index is older than [MAX_AGE_MILLIS], and on each refresh.
 */
@Service(Service.Level.APP)
class DataSearchIndex(private val scope: CoroutineScope) : Disposable {
  internal val store = DataObjectIndexStore(PathManager.getSystemDir().resolve("restudio-data").resolve("index"))

  /** The loaded indexes. [NONE] marks a connection without an index file. */
  private val cache = ConcurrentHashMap<String, ConnectionIndex>()
  private val building = ConcurrentHashMap.newKeySet<String>()

  init {
    DataConnections.getInstance().addListener({ removeUnused() }, this)
  }

  /** The index of [connectionId], or null when the connection has no index yet. */
  fun index(connectionId: String): ConnectionIndex? =
    cache.computeIfAbsent(connectionId) { store.load(it) ?: NONE.copy(connectionId = it) }.takeIf { it.builtAt > 0 }

  /** All the objects of [connections] that match [pattern], the best match first. */
  fun search(pattern: String, connections: List<ConnectionConfig>, checkCanceled: () -> Unit = {}): List<Match> {
    val matches = ArrayList<Match>()
    for (config in connections) {
      val index = index(config.id) ?: continue
      for (item in index.objects) {
        checkCanceled()
        val weight = DataObjectMatcher.weight(pattern, item) ?: continue
        matches += Match(config, item, weight)
      }
    }
    return matches.sortedWith(compareByDescending<Match> { it.weight }.thenBy { it.item.searchName.lowercase() })
  }

  /** Builds the index of [connectionId] again when it is missing or older than [MAX_AGE_MILLIS]. */
  fun refreshIfOld(project: Project, connectionId: String) {
    val index = index(connectionId)
    if (index == null || System.currentTimeMillis() - index.builtAt > MAX_AGE_MILLIS) rebuild(project, connectionId)
  }

  /**
   * Builds the index of [connectionId] again in the background, through the session of [project]. It connects when
   * necessary. Gives null when a build of the connection is running. [done] gets the result on a background thread.
   */
  fun rebuild(project: Project, connectionId: String, done: (Result<ConnectionIndex>) -> Unit = {}): Job? {
    if (!building.add(connectionId)) return null
    val sessions = DataSessions.getInstance(project)
    return sessions.scope.launch {
      val access = object : SessionAccess {
        override suspend fun <T> use(block: (DataSession) -> T): T = sessions.use(connectionId, block)
      }
      val result = try {
        Result.success(DataObjectIndexer.build(connectionId, access))
      }
      catch (e: CancellationException) {
        building.remove(connectionId)
        throw e
      }
      catch (e: Exception) {
        LOG.info("Cannot build the search index of $connectionId", e)
        Result.failure(e)
      }
      result.onSuccess { index ->
        // The connection can be removed while the build runs. Its index is then not kept.
        if (DataConnections.getInstance().find(connectionId) != null) put(index)
      }
      building.remove(connectionId)
      done(result)
    }
  }

  /** Keeps [index] in memory and on disk. */
  fun put(index: ConnectionIndex) {
    cache[index.connectionId] = index
    try {
      store.save(index)
    }
    catch (e: Exception) {
      LOG.warn("Cannot save the search index of ${index.connectionId}", e)
    }
  }

  /** Deletes the indexes of the connections that are removed. */
  private fun removeUnused() {
    val ids = DataConnections.getInstance().all.map { it.id }.toSet()
    cache.keys.removeIf { it !in ids }
    scope.launch(Dispatchers.IO) {
      runCatching { store.connectionIds().filter { it !in ids }.forEach(store::delete) }
    }
  }

  override fun dispose() = Unit

  /** One search result: [item] of the connection [config]. A higher [weight] is a better match. */
  data class Match(val config: ConnectionConfig, val item: IndexedObject, val weight: Int)

  companion object {
    /** The tree builds an index again when it loads a connection and the index is older than this. */
    const val MAX_AGE_MILLIS = 5 * 60 * 1000L
    private val NONE = ConnectionIndex("", 0, emptyList(), false)
    private val LOG = logger<DataSearchIndex>()

    fun getInstance(): DataSearchIndex = service()
  }
}
