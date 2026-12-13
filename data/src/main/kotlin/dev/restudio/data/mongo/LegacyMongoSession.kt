package dev.restudio.data.mongo

import com.mongodb.ConnectionString
import dev.restudio.data.DataBundle
import dev.restudio.data.api.CompletionModel
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.EditTarget
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.RowEdit
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.TlsMode
import dev.restudio.data.model.TlsSupport
import org.bson.BsonArray
import org.bson.BsonBoolean
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonInt64
import org.bson.BsonObjectId
import org.bson.BsonString
import org.bson.BsonValue
import org.bson.types.ObjectId

/**
 * A MongoDB session through the legacy driver (3.12), for MongoDB 3.x servers.
 *
 * The console reads the same calls as [MongoSession]. Most calls go to the server as database commands, for example
 * `insert`, `update` and `listCollections`. A find and an aggregation go through the driver, so MongoDB 3.0 works too.
 */
class LegacyMongoSession(private val client: LegacyMongoClient, private val defaultDatabase: String?) : DataSession, MongoStore {
  override val consoleExtension: String = "js"

  /** The database of the console. The `use <name>` command changes it. */
  private var current: String = defaultDatabase ?: "test"

  override fun children(parent: DataNode?): List<DataNode> = when (parent?.kind) {
    null -> {
      val names = defaultDatabase?.let(::listOf) ?: databaseNames().sortedWith(compareBy({ it in SYSTEM_DATABASES }, { it }))
      names.map { DataNode(NodeKind.DATABASE, it, mapOf(MongoJson.DATABASE to it)) }
    }
    NodeKind.DATABASE -> collectionInfos(parent.path.getValue(MongoJson.DATABASE))
      .map { it.getString("name").value to it.getString("type", BsonString("collection")).value }
      .sortedBy { it.first.lowercase() }
      .map { (name, type) ->
        val kind = if (type == "view") NodeKind.VIEW else NodeKind.COLLECTION
        DataNode(kind, name, parent.path + (MongoJson.COLLECTION to name))
      }
    NodeKind.COLLECTION -> indexes(parent.path.getValue(MongoJson.DATABASE), parent.path.getValue(MongoJson.COLLECTION)).map { index ->
      val keys = index.getDocument("key").toJson(MongoJson.COMPACT)
      val unique = index["unique"]?.let { it.isBoolean && it.asBoolean().value } == true
      DataNode(NodeKind.KEY, index.getString("name").value, parent.path, keys + if (unique) " unique" else "", leaf = true)
    }
    else -> emptyList()
  }

  override fun previewQuery(node: DataNode): String? {
    if (node.kind != NodeKind.COLLECTION && node.kind != NodeKind.VIEW) return null
    current = node.path.getValue(MongoJson.DATABASE)
    return "${MongoCommand.collectionRef(node.path.getValue(MongoJson.COLLECTION))}.find({}).limit(${MongoSession.PREVIEW_ROWS})"
  }

  override fun execute(text: String): QueryResult {
    val start = System.nanoTime()
    fun elapsed() = (System.nanoTime() - start) / 1_000_000
    return when (val command = MongoCommand.parse(text)) {
      is MongoCommand.Use -> {
        current = command.database
        QueryResult.Message(DataBundle.message("mongo.use", current), elapsed())
      }
      is MongoCommand.RunCommand -> table(listOf(command(if (command.admin) ADMIN else current, command.document)), false, elapsed())
      is MongoCommand.CollectionCall -> call(command, ::elapsed)
      is MongoCommand.DatabaseCall -> databaseCall(command, ::elapsed)
      is MongoCommand.Show -> show(command.what, ::elapsed)
      is MongoCommand.Value -> QueryResult.Message(MongoJson.show(command.value) ?: "null", elapsed())
    }
  }

  private fun show(what: String, elapsed: () -> Long): QueryResult = when (what) {
    "dbs", "databases" -> {
      val rows = command(ADMIN, BsonDocument("listDatabases", BsonInt32(1))).getArray("databases").map { it.asDocument() }
        .map { listOf(MongoJson.show(it["name"]), MongoJson.show(it["sizeOnDisk"]), MongoJson.show(it["empty"])) }
      QueryResult.Table(listOf("name", "sizeOnDisk", "empty"), rows, false, elapsed())
    }
    "collections", "tables" -> QueryResult.Table(listOf("name"), collectionNames(current).map { listOf(it) }, false, elapsed())
    "users" -> table(users(current), false, elapsed())
    else -> throw IllegalArgumentException(DataBundle.message("mongo.error.method", "show $what"))
  }

  private fun databaseCall(command: MongoCommand.DatabaseCall, elapsed: () -> Long): QueryResult {
    val args = command.args
    fun missing(): Nothing = throw IllegalArgumentException(DataBundle.message("mongo.error.method", command.method))
    return when (command.method) {
      "getName" -> QueryResult.Message(current, elapsed())
      "getCollectionNames" -> QueryResult.Table(listOf("name"), collectionNames(current).map { listOf(it) }, false, elapsed())
      "getCollectionInfos" -> table(collectionInfos(current), false, elapsed())
      "stats" -> table(listOf(command(current, BsonDocument("dbStats", BsonInt32(1)))), false, elapsed())
      "createCollection" -> {
        val name = args.getOrNull(0)?.asString()?.value ?: missing()
        val create = BsonDocument("create", BsonString(name))
        args.getOrNull(1)?.asDocument()?.forEach { (key, value) -> create[key] = value }
        command(current, create)
        QueryResult.Message(DataBundle.message("mongo.collection.created", name), elapsed())
      }
      "dropDatabase" -> {
        command(current, BsonDocument("dropDatabase", BsonInt32(1)))
        QueryResult.Message(DataBundle.message("mongo.database.dropped", current), elapsed())
      }
      "getUsers" -> table(users(current), false, elapsed())
      "currentOp" -> {
        val request = BsonDocument("currentOp", BsonInt32(1))
        args.getOrNull(0)?.asDocument()?.forEach { (key, value) -> request[key] = value }
        table(command(ADMIN, request).getArray("inprog").map { it.asDocument() }, true, elapsed())
      }
      "killOp" -> {
        val op = args.getOrNull(0) ?: missing()
        command(ADMIN, BsonDocument("killOp", BsonInt32(1)).append("op", op))
        QueryResult.Message(DataBundle.message("mongo.killed", MongoJson.show(op).orEmpty()), elapsed())
      }
      "serverStatus" -> table(listOf(command(ADMIN, BsonDocument("serverStatus", BsonInt32(1)))), false, elapsed())
      "version" -> QueryResult.Message(command(ADMIN, BsonDocument("buildInfo", BsonInt32(1))).getString("version").value, elapsed())
      else -> missing()
    }
  }

  private fun call(command: MongoCommand.CollectionCall, elapsed: () -> Long): QueryResult {
    val name = command.collection
    val args = command.args
    fun arg(i: Int): BsonDocument = args.getOrNull(i)?.asDocument() ?: BsonDocument()
    fun missing(): Nothing = throw IllegalArgumentException(DataBundle.message("mongo.error.method", command.method))
    fun message(text: String) = QueryResult.Message(text, elapsed())
    val limit = command.modifiers["limit"]?.asNumber()?.intValue()
    return when (command.method) {
      "find" -> {
        if (command.modifiers.keys.any { it in COUNT_MODIFIERS }) return message(count(current, name, arg(0)).toString())
        val projection = (command.modifiers["projection"] ?: args.getOrNull(1))?.asDocument()
        val skip = command.modifiers["skip"]?.asNumber()?.intValue() ?: 0
        val max = minOf(limit?.takeIf { it > 0 } ?: (MongoSession.MAX_ROWS + 1), MongoSession.MAX_ROWS + 1)
        val list = find(current, name, arg(0), projection, command.modifiers["sort"]?.asDocument(), skip, max)
        table(list, true, elapsed(), name)
      }
      "findOne" -> table(find(current, name, arg(0), args.getOrNull(1)?.asDocument(), null, 0, 1), false, elapsed(), name)
      "aggregate" -> {
        val pipeline = args.getOrNull(0)?.asArray()?.map { it.asDocument() } ?: emptyList()
        table(client.aggregate(current, name, pipeline, MongoSession.MAX_ROWS + 1), true, elapsed())
      }
      "countDocuments", "count" -> message(count(current, name, arg(0)).toString())
      "estimatedDocumentCount" -> message(number(command(current, BsonDocument("count", BsonString(name))), "n").toString())
      "distinct" -> {
        val key = args.getOrNull(0)?.asString()?.value ?: missing()
        val reply = command(current, BsonDocument("distinct", BsonString(name)).append("key", BsonString(key)).append("query", arg(1)))
        val values = reply.getArray("values")
        QueryResult.Table(listOf("value"), values.take(MongoSession.MAX_ROWS).map { listOf(MongoJson.show(it)) }, values.size > MongoSession.MAX_ROWS, elapsed())
      }
      "insertOne" -> {
        val id = insert(current, name, arg(0))
        message(DataBundle.message("mongo.inserted", 1, MongoJson.show(id).orEmpty()))
      }
      "insertMany" -> {
        val documents = (args.getOrNull(0)?.asArray() ?: missing()).map { withId(it.asDocument()) }
        val reply = write(current, BsonDocument("insert", BsonString(name)).append("documents", BsonArray(documents)))
        message(DataBundle.message("mongo.inserted", number(reply, "n"), ""))
      }
      "updateOne", "updateMany", "replaceOne" -> {
        val reply = update(current, name, arg(0), arg(1), multi = command.method == "updateMany")
        message(DataBundle.message("mongo.updated", number(reply, "n"), number(reply, "nModified")))
      }
      "deleteOne", "deleteMany" -> message(DataBundle.message("mongo.deleted", delete(current, name, arg(0), command.method == "deleteMany")))
      "createIndex" -> {
        val keys = arg(0)
        val index = BsonDocument("key", keys).append("name", BsonString(arg(1).getString("name", BsonString(indexName(keys))).value))
        arg(1).forEach { (key, value) -> if (key != "name") index[key] = value }
        command(current, BsonDocument("createIndexes", BsonString(name)).append("indexes", BsonArray(listOf(index))))
        message(index.getString("name").value)
      }
      "getIndexes" -> table(indexes(current, name), false, elapsed())
      "dropIndex" -> {
        val index = args.getOrNull(0) ?: missing()
        command(current, BsonDocument("dropIndexes", BsonString(name)).append("index", index))
        message(DataBundle.message("mongo.index.dropped", MongoJson.show(index).orEmpty()))
      }
      "findOneAndUpdate", "findOneAndReplace", "findOneAndDelete" -> {
        val request = BsonDocument("findAndModify", BsonString(name)).append("query", arg(0))
        if (command.method == "findOneAndDelete") request["remove"] = BsonBoolean.TRUE else request["update"] = arg(1)
        val value = command(current, request)["value"]
        table(listOfNotNull(value?.takeIf { it.isDocument }?.asDocument()), false, elapsed())
      }
      "renameCollection" -> {
        val target = args.getOrNull(0)?.asString()?.value ?: missing()
        command(ADMIN, BsonDocument("renameCollection", BsonString("$current.$name")).append("to", BsonString("$current.$target")))
        message(DataBundle.message("mongo.renamed", name, target))
      }
      "drop" -> {
        command(current, BsonDocument("drop", BsonString(name)))
        message(DataBundle.message("mongo.dropped", name))
      }
      else -> missing()
    }
  }

  /** A table of [documents]. A find result with a [collection] can change. */
  private fun table(documents: List<BsonDocument>, limited: Boolean, millis: Long, collection: String? = null): QueryResult.Table {
    val truncated = limited && documents.size > MongoSession.MAX_ROWS
    return MongoJson.table(documents.take(MongoSession.MAX_ROWS), truncated, millis, collection?.let { current }, collection)
  }

  /** Changes the documents one by one with `$set`, `delete` and `insert`, as [MongoSession.applyEdits] does. */
  override fun applyEdits(target: EditTarget, edits: List<RowEdit>): Int {
    val database = target.handle.getValue(MongoJson.DATABASE)
    val collection = target.handle.getValue(MongoJson.COLLECTION)
    for (edit in edits) {
      val filter = BsonDocument(MongoJson.ID, MongoJson.id(edit.key[MongoJson.ID]))
      val count = when (edit) {
        is RowEdit.Update -> {
          val set = BsonDocument()
          edit.changes.forEach { (field, text) -> set[field] = MongoJson.cell(text) }
          number(update(database, collection, filter, BsonDocument("\$set", set), multi = false), "n")
        }
        is RowEdit.Delete -> delete(database, collection, filter, many = false)
        is RowEdit.Insert -> {
          insert(database, collection, MongoJson.insertDocument(edit.values))
          1L
        }
      }
      check(count == 1L) { DataBundle.message("edit.error.rows", count) }
    }
    return edits.size
  }

  override fun completionModel(): CompletionModel {
    val tables = collectionNames(current).take(MAX_COMPLETION_COLLECTIONS).map { name ->
      val fields = LinkedHashSet<String>()
      find(current, name, BsonDocument(), null, null, 0, SAMPLE_DOCUMENTS).forEach { fields += it.keys }
      CompletionModel.TableInfo(null, name, fields.toList())
    }
    return CompletionModel(tables, MongoSession.METHODS)
  }

  override fun close() {
    client.close()
  }

  // MongoStore

  /** Runs [command]. A reply with `ok: 0` is an error with the message of the server. */
  override fun command(database: String, command: BsonDocument): BsonDocument {
    val reply = client.command(database, command)
    val ok = reply["ok"]
    if (ok != null && ok.isNumber && ok.asNumber().doubleValue() == 0.0) error(reply.getString("errmsg", BsonString(reply.toJson(MongoJson.COMPACT))).value)
    return reply
  }

  override fun find(database: String, collection: String, filter: BsonDocument, projection: BsonDocument?, sort: BsonDocument?, skip: Int, limit: Int): List<BsonDocument> =
    client.find(database, collection, filter, projection, sort, skip, limit)

  override fun count(database: String, collection: String, filter: BsonDocument): Long =
    number(command(database, BsonDocument("count", BsonString(collection)).append("query", filter)), "n")

  override fun insert(database: String, collection: String, document: BsonDocument): BsonValue? {
    val withId = withId(document)
    write(database, BsonDocument("insert", BsonString(collection)).append("documents", BsonArray(listOf(withId))))
    return withId[MongoJson.ID]
  }

  override fun replace(database: String, collection: String, filter: BsonDocument, document: BsonDocument): Long =
    number(update(database, collection, filter, document, multi = false), "n")

  override fun deleteMany(database: String, collection: String, filter: BsonDocument): Long = delete(database, collection, filter, many = true)

  private fun update(database: String, collection: String, filter: BsonDocument, update: BsonDocument, multi: Boolean): BsonDocument {
    val statement = BsonDocument("q", filter).append("u", update).append("multi", BsonBoolean.valueOf(multi))
    return write(database, BsonDocument("update", BsonString(collection)).append("updates", BsonArray(listOf(statement))))
  }

  private fun delete(database: String, collection: String, filter: BsonDocument, many: Boolean): Long {
    val statement = BsonDocument("q", filter).append("limit", BsonInt32(if (many) 0 else 1))
    return number(write(database, BsonDocument("delete", BsonString(collection)).append("deletes", BsonArray(listOf(statement)))), "n")
  }

  /** Runs a write command. A write error is in the reply with `ok: 1`, so this call checks it. */
  private fun write(database: String, command: BsonDocument): BsonDocument {
    val reply = command(database, command)
    val problem = reply.getArray("writeErrors", BsonArray()).firstOrNull()?.asDocument() ?: reply["writeConcernError"]?.asDocument()
    problem?.let { error(it.getString("errmsg", BsonString(it.toJson(MongoJson.COMPACT))).value) }
    return reply
  }

  /** The documents of a command cursor, also of its later batches. It stops after [max] documents. */
  private fun cursor(database: String, reply: BsonDocument, max: Int = Int.MAX_VALUE): List<BsonDocument> {
    var cursor = reply.getDocument("cursor")
    val result = cursor.getArray("firstBatch").map { it.asDocument() }.toMutableList()
    val collection = cursor.getString("ns").value.substringAfter('.')
    var id = cursor["id"]?.asNumber()?.longValue() ?: 0L
    while (id != 0L && result.size < max) {
      cursor = command(database, BsonDocument("getMore", BsonInt64(id)).append("collection", BsonString(collection))).getDocument("cursor")
      result += cursor.getArray("nextBatch").map { it.asDocument() }
      id = cursor["id"]?.asNumber()?.longValue() ?: 0L
    }
    if (id != 0L) {
      runCatching { command(database, BsonDocument("killCursors", BsonString(collection)).append("cursors", BsonArray(listOf(BsonInt64(id))))) }
    }
    return result.take(max)
  }

  private fun databaseNames(): List<String> =
    command(ADMIN, BsonDocument("listDatabases", BsonInt32(1))).getArray("databases").map { it.asDocument().getString("name").value }

  private fun collectionInfos(database: String): List<BsonDocument> = cursor(database, command(database, BsonDocument("listCollections", BsonInt32(1))))

  private fun collectionNames(database: String): List<String> = collectionInfos(database).map { it.getString("name").value }.sorted()

  private fun indexes(database: String, collection: String): List<BsonDocument> =
    cursor(database, command(database, BsonDocument("listIndexes", BsonString(collection))))

  private fun users(database: String): List<BsonDocument> =
    command(database, BsonDocument("usersInfo", BsonInt32(1))).getArray("users").map { it.asDocument() }

  companion object {
    private const val ADMIN = "admin"
    private const val MAX_COMPLETION_COLLECTIONS = 1000
    private const val SAMPLE_DOCUMENTS = 20
    private const val TIMEOUT_SECONDS = 10
    private val COUNT_MODIFIERS = setOf("count", "itcount", "size")
    private val SYSTEM_DATABASES = setOf("admin", "config", "local")

    /** Opens a session with the same settings as [MongoAdapter]: the URL or the hosts, the user and TLS. */
    fun connect(config: ConnectionConfig, password: String?): LegacyMongoSession {
      val text = if (config.usesUrl) config.url.trim() else config.host.takeIf { it.startsWith("mongodb://") || it.startsWith("mongodb+srv://") }
      val connectionString = text?.let(::ConnectionString)
      val user = config.user.takeIf { it.isNotEmpty() && connectionString?.credential == null }
      val tls = config.tlsMode != TlsMode.DISABLE
      val settings = LegacyMongoClient.Settings(
        connectionString = text,
        hosts = if (text == null) config.endpoints() else emptyList(),
        user = user,
        authDatabase = ADMIN,
        password = password.orEmpty(),
        sslContext = if (tls) TlsSupport.sslContext(config.tlsMode, config.tlsCaFile) else null,
        invalidHostNameAllowed = config.tlsMode == TlsMode.REQUIRE,
        timeoutSeconds = TIMEOUT_SECONDS,
      )
      val database = if (connectionString != null) connectionString.database else config.database.ifEmpty { null }
      val client = LegacyMongoClient.open(settings)
      val session = LegacyMongoSession(client, database)
      try {
        session.command(database ?: ADMIN, BsonDocument("ping", BsonInt32(1)))
      }
      catch (e: Exception) {
        client.close()
        throw e
      }
      return session
    }

    /** The default index name of the driver: `field_1_other_-1`. */
    fun indexName(keys: BsonDocument): String = keys.entries.joinToString("_") { (field, value) -> "${field}_${MongoJson.show(value)}" }

    /** A count in a reply. The server can give it as an Int32, an Int64 or a Double. */
    private fun number(reply: BsonDocument, field: String): Long = reply[field]?.takeIf { it.isNumber }?.asNumber()?.longValue() ?: 0L

    /** The document with an `_id`. The driver makes the `_id` on the client too, so the insert can give it. */
    private fun withId(document: BsonDocument): BsonDocument =
      if (document.containsKey(MongoJson.ID)) document else BsonDocument(MongoJson.ID, BsonObjectId(ObjectId())).apply { putAll(document) }
  }
}
