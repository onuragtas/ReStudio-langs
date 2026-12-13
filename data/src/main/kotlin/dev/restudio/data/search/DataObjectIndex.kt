package dev.restudio.data.search

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.logger
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.redis.RedisSession
import dev.restudio.data.schema.SchemaObjects
import dev.restudio.data.redis.redis
import kotlinx.coroutines.CancellationException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * One object of a connection for the search: a table, a view, a schema, a collection, an index, a topic, a Redis key or
 * a Redis key group.
 *
 * [trail] holds the tree nodes above [node], from the top of the connection. The tree uses them to show the node.
 */
data class IndexedObject(val node: DataNode, val trail: List<DataNode>) {
  /** The name that the search matches. A Redis key gives its full name, a key group gives its prefix. */
  val searchName: String
    get() = when (node.kind) {
      NodeKind.KEY -> node.path[RedisSession.KEY] ?: node.name
      NodeKind.FOLDER -> node.path[RedisSession.PREFIX] ?: node.name
      else -> node.name
    }

  /** The names of the databases and the schemas above the node, then the node name, with `.` between them. */
  val qualifiedName: String
    get() = (trail.filter { it.kind == NodeKind.DATABASE || it.kind == NodeKind.SCHEMA }.map { it.name } + node.name).joinToString(".")
}

/** The objects of one connection, as the last build found them. [truncated] is true when the build stopped at a limit. */
data class ConnectionIndex(val connectionId: String, val builtAt: Long, val objects: List<IndexedObject>, val truncated: Boolean)

/** Gives the weight of a name for a search text. The weight orders the results: exact, then prefix, then word start, then substring. */
object DataObjectMatcher {
  private const val EXACT = 4000
  private const val PREFIX = 3000
  private const val WORD_START = 2000
  private const val SUBSTRING = 1000
  private const val WORD_SEPARATORS = "_.:-/ $"
  private const val COMMENT_WEIGHT = 1

  /** The weight of [text] for [pattern], or null when it does not match. The match ignores the case. A shorter name gets more weight. */
  fun weight(pattern: String, text: String): Int? {
    val p = pattern.trim().lowercase()
    if (p.isEmpty()) return null
    val t = text.lowercase()
    val base = when {
      t == p -> EXACT
      t.startsWith(p) -> PREFIX
      wordStart(t, p) -> WORD_START
      t.contains(p) -> SUBSTRING
      else -> return null
    }
    return base - minOf(t.length, SUBSTRING - 1)
  }

  /**
   * The weight of [item] for [pattern]. A pattern with a `.` also matches the qualified name, for example `sales.orders`.
   * A pattern that is only in the comment of the object gives the lowest weight.
   */
  fun weight(pattern: String, item: IndexedObject): Int? {
    val byName = weight(pattern, item.searchName)
      ?: COMMENT_WEIGHT.takeIf { pattern.isNotBlank() && item.node.comment?.contains(pattern.trim(), ignoreCase = true) == true }
    if ('.' !in pattern) return byName
    val byQualified = weight(pattern, item.qualifiedName)
    return listOfNotNull(byName, byQualified).maxOrNull()
  }

  private fun wordStart(text: String, pattern: String): Boolean {
    var index = text.indexOf(pattern, 1)
    while (index > 0) {
      if (text[index - 1] in WORD_SEPARATORS) return true
      index = text.indexOf(pattern, index + 1)
    }
    return false
  }
}

/** Gives the session of one connection to the [DataObjectIndexer]. Each call can wait for other users of the session. */
interface SessionAccess {
  suspend fun <T> use(block: (DataSession) -> T): T
}

/**
 * Reads the objects of a connection for the search.
 *
 * The indexer walks the tree like a user: it opens the databases, the schemas and the folders, and keeps the tables,
 * the views, the collections and the schemas. It does not read the columns. Each tree call gets the session again, so
 * the tree and the console can use the session between the calls.
 *
 * A Redis database has no tree of objects. The indexer reads the first [REDIS_KEY_LIMIT] keys with `SCAN` and makes
 * the key groups from them, as the tree does. A larger database thus gives only a part of its keys, and the index is
 * marked as truncated. The indexer stops at [MAX_OBJECTS] objects too.
 */
object DataObjectIndexer {
  const val MAX_OBJECTS = 50_000
  const val REDIS_KEY_LIMIT = 10_000
  private const val MAX_DEPTH = 4
  private const val REDIS_SEPARATOR = ':'
  private val LOG = logger<DataObjectIndexer>()

  /** The kinds that the search finds. */
  private val INDEXED = setOf(NodeKind.DATABASE, NodeKind.SCHEMA, NodeKind.TABLE, NodeKind.VIEW, NodeKind.COLLECTION)

  /** The kinds whose children the indexer reads. */
  private val EXPANDED = setOf(NodeKind.DATABASE, NodeKind.SCHEMA, NodeKind.FOLDER)

  suspend fun build(connectionId: String, access: SessionAccess): ConnectionIndex {
    val redis = access.use { it.redis() != null }
    if (redis) {
      val keys = access.use { it.redis()!!.scanKeys(REDIS_KEY_LIMIT) }
      return ConnectionIndex(connectionId, System.currentTimeMillis(), redisObjects(keys), keys.size >= REDIS_KEY_LIMIT)
    }
    val objects = ArrayList<IndexedObject>()
    var truncated = false
    suspend fun walk(parent: DataNode?, trail: List<DataNode>, depth: Int) {
      val children = try {
        access.use { it.children(parent) }
      }
      catch (e: CancellationException) {
        throw e
      }
      catch (e: Exception) {
        // The top level must load, or the index is empty. A deeper node can fail, for example on a schema without rights.
        if (parent == null) throw e
        LOG.info("Cannot read the children of ${parent.name} for the search index", e)
        return
      }
      for (child in children) {
        if (objects.size >= MAX_OBJECTS) {
          truncated = true
          return
        }
        val node = child.copy(detail = null)
        if (child.kind in INDEXED || child.path.containsKey(SchemaObjects.OBJECT_TYPE)) objects += IndexedObject(node, trail)
        if (!child.leaf && child.kind in EXPANDED && depth < MAX_DEPTH) walk(node, trail + node, depth + 1)
      }
    }
    walk(null, emptyList(), 0)
    return ConnectionIndex(connectionId, System.currentTimeMillis(), objects, truncated)
  }

  /** The keys and the key groups of [keys]. The groups split at `:`, like the tree: `user:42:name` is in `user` and `user:42`. */
  fun redisObjects(keys: List<String>): List<IndexedObject> {
    val groups = LinkedHashMap<String, IndexedObject>()
    val leaves = ArrayList<IndexedObject>()
    for (key in keys.sorted()) {
      val parts = key.split(REDIS_SEPARATOR)
      val trail = ArrayList<DataNode>()
      var prefix = ""
      for (part in parts.dropLast(1)) {
        prefix += part + REDIS_SEPARATOR
        val group = DataNode(NodeKind.FOLDER, part, mapOf(RedisSession.PREFIX to prefix))
        groups.getOrPut(prefix) { IndexedObject(group, trail.toList()) }
        trail += group
      }
      leaves += IndexedObject(DataNode(NodeKind.KEY, parts.last(), mapOf(RedisSession.KEY to key), leaf = true), trail)
    }
    return groups.values + leaves
  }
}

/** Reads and writes the indexes of the connections, one JSON file for each connection in [dir]. */
class DataObjectIndexStore(private val dir: Path) {
  fun save(index: ConnectionIndex) {
    Files.createDirectories(dir)
    val target = file(index.connectionId)
    // A full file replaces the old one, so a reader never sees half a file.
    val temp = Files.createTempFile(dir, "index", ".tmp")
    try {
      Files.writeString(temp, IndexJson.write(index))
      Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }
    finally {
      Files.deleteIfExists(temp)
    }
  }

  /** The saved index of [connectionId], or null when there is no file or the file is not valid. */
  fun load(connectionId: String): ConnectionIndex? {
    val file = file(connectionId)
    if (!Files.isRegularFile(file)) return null
    return try {
      IndexJson.read(Files.readString(file))
    }
    catch (e: Exception) {
      LOG.info("Cannot read the search index $file", e)
      null
    }
  }

  fun delete(connectionId: String) {
    Files.deleteIfExists(file(connectionId))
  }

  /** The connection ids that have a saved index. */
  fun connectionIds(): List<String> {
    if (!Files.isDirectory(dir)) return emptyList()
    return Files.list(dir).use { files ->
      files.map { it.fileName.toString() }.filter { it.endsWith(EXTENSION) }.map { it.removeSuffix(EXTENSION) }.toList()
    }
  }

  private fun file(connectionId: String): Path = dir.resolve(connectionId.replace(Regex("[^A-Za-z0-9_-]"), "_") + EXTENSION)

  private companion object {
    const val EXTENSION = ".json"
    val LOG = logger<DataObjectIndexStore>()
  }
}

/** The JSON form of a [ConnectionIndex]. [VERSION] changes when the form changes; a file with another version is not read. */
internal object IndexJson {
  private const val VERSION = 1

  fun write(index: ConnectionIndex): String {
    val json = JsonObject()
    json.addProperty("version", VERSION)
    json.addProperty("connectionId", index.connectionId)
    json.addProperty("builtAt", index.builtAt)
    json.addProperty("truncated", index.truncated)
    val objects = JsonArray()
    for (item in index.objects) {
      val entry = node(item.node)
      entry.add("trail", JsonArray().also { array -> item.trail.forEach { array.add(node(it)) } })
      objects.add(entry)
    }
    json.add("objects", objects)
    return json.toString()
  }

  fun read(text: String): ConnectionIndex {
    val json = JsonParser.parseString(text).asJsonObject
    require(json.get("version")?.asInt == VERSION) { "Unknown index version" }
    val objects = json.getAsJsonArray("objects").map { element ->
      val entry = element.asJsonObject
      IndexedObject(node(entry), entry.getAsJsonArray("trail").map { node(it.asJsonObject) })
    }
    return ConnectionIndex(json.get("connectionId").asString, json.get("builtAt").asLong, objects, json.get("truncated").asBoolean)
  }

  private fun node(node: DataNode): JsonObject = JsonObject().apply {
    addProperty("kind", node.kind.name)
    addProperty("name", node.name)
    add("path", JsonObject().also { path -> node.path.forEach { (key, value) -> path.addProperty(key, value) } })
    if (node.leaf) addProperty("leaf", true)
    node.comment?.let { addProperty("comment", it) }
  }

  private fun node(json: JsonObject): DataNode = DataNode(
    kind = NodeKind.valueOf(json.get("kind").asString),
    name = json.get("name").asString,
    path = json.getAsJsonObject("path").entrySet().associate { (key, value) -> key to value.asString },
    leaf = json.get("leaf")?.asBoolean == true,
    comment = json.get("comment")?.asString,
  )
}
