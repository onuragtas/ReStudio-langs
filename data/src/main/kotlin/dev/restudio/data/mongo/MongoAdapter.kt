package dev.restudio.data.mongo

import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.MongoCredential
import com.mongodb.ServerAddress
import com.mongodb.MongoNamespace
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.client.MongoDatabase
import dev.restudio.data.DataBundle
import dev.restudio.data.api.CompletionModel
import dev.restudio.data.api.DataAdapter
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.EditTarget
import dev.restudio.data.api.RowEdit
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.MongoDriver
import dev.restudio.data.model.TlsMode
import dev.restudio.data.model.TlsSupport
import org.bson.BsonArray
import org.bson.BsonDocument
import org.bson.BsonNull
import org.bson.BsonValue
import org.bson.Document
import org.bson.json.JsonMode
import org.bson.json.JsonWriterSettings
import java.util.concurrent.TimeUnit

class MongoAdapter : DataAdapter {
  /** Opens a session with the driver of [ConnectionConfig.mongoDriver]. */
  override fun connect(config: ConnectionConfig, password: String?): DataSession = when (config.mongoDriver) {
    MongoDriver.MODERN -> connectModern(config, password)
    MongoDriver.LEGACY -> LegacyMongoSession.connect(config, password)
    MongoDriver.AUTO -> try {
      connectModern(config, password)
    }
    catch (e: Exception) {
      if (!MongoDriverChoice.needsLegacy(e)) throw e
      LegacyMongoSession.connect(config, password)
    }
  }

  private fun connectModern(config: ConnectionConfig, password: String?): MongoSession {
    val builder = MongoClientSettings.builder()
      .applyToClusterSettings { it.serverSelectionTimeout(10, TimeUnit.SECONDS) }
      .applyToSocketSettings { it.connectTimeout(10, TimeUnit.SECONDS) }
    // A connection string, for example for a replica set or Atlas. Earlier versions took it in the host field.
    val text = if (config.usesUrl) config.url.trim() else config.host.takeIf { it.startsWith("mongodb://") || it.startsWith("mongodb+srv://") }
    val connectionString = text?.let(::ConnectionString)
    if (connectionString != null) {
      builder.applyConnectionString(connectionString)
    }
    else {
      builder.applyToClusterSettings { it.hosts(config.endpoints().map { (host, port) -> ServerAddress(host, port) }) }
    }
    if (config.tlsMode != TlsMode.DISABLE) {
      builder.applyToSslSettings {
        it.enabled(true)
        it.invalidHostNameAllowed(config.tlsMode == TlsMode.REQUIRE)
        it.context(TlsSupport.sslContext(config.tlsMode, config.tlsCaFile))
      }
    }
    if (config.user.isNotEmpty() && connectionString?.credential == null) {
      builder.credential(MongoCredential.createCredential(config.user, authDatabase(text), password.orEmpty().toCharArray()))
    }
    // The database of the connection string, for example `/shop` in `mongodb://host/shop`, is the default database.
    val database = if (connectionString != null) connectionString.database else config.database.ifEmpty { null }
    val client = MongoClients.create(builder.build())
    try {
      client.getDatabase(database ?: "admin").runCommand(Document("ping", 1))
    }
    catch (e: Exception) {
      client.close()
      throw e
    }
    return MongoSession(client, database)
  }

  companion object {
    private const val AUTH_DATABASE = "admin"

    /** The database of the user: `authSource` of the URL, else "admin". The driver reads `authSource` only for a URL with a user. */
    internal fun authDatabase(url: String?): String =
      url?.let { Regex("[?&]authSource=([^&]+)").find(it) }?.groupValues?.get(1)?.let { java.net.URLDecoder.decode(it, Charsets.UTF_8) } ?: AUTH_DATABASE
  }
}

/**
 * The tree shows the databases, their collections and the indexes of a collection.
 *
 * The console takes mongosh-like calls: `db.orders.find({status: "paid"}).limit(10)`, `db.orders.aggregate([...])`,
 * `db.orders.insertOne({...})`, `db.runCommand({...})`, `db.getCollectionNames()`, `show dbs`, `print(...)`. The
 * arguments are relaxed JSON. The console has no JavaScript engine: it reads only these calls.
 */
class MongoSession(internal val client: MongoClient, private val defaultDatabase: String?) : DataSession {
  override val consoleExtension: String = "js"

  /** The database of the console. The `use <name>` command changes it. */
  private var current: String = defaultDatabase ?: "test"

  /** The server limit of a read in milliseconds (`maxTimeMS`); 0 means no limit. */
  @Volatile
  private var maxTimeMillis = 0L

  override fun setStatementTimeout(seconds: Int) {
    maxTimeMillis = seconds.coerceAtLeast(0) * 1000L
  }

  override fun children(parent: DataNode?): List<DataNode> = when (parent?.kind) {
    null -> {
      val names = if (defaultDatabase != null) listOf(defaultDatabase)
      else client.listDatabaseNames().toList().sortedWith(compareBy({ it in SYSTEM_DATABASES }, { it }))
      names.map { DataNode(NodeKind.DATABASE, it, mapOf(DATABASE to it)) }
    }
    NodeKind.DATABASE -> {
      val database = client.getDatabase(parent.path.getValue(DATABASE))
      database.listCollections().map { it.getString("name") to it.getString("type") }.toList()
        .sortedBy { it.first.lowercase() }
        .map { (name, type) ->
          val kind = if (type == "view") NodeKind.VIEW else NodeKind.COLLECTION
          DataNode(kind, name, parent.path + (COLLECTION to name))
        }
    }
    NodeKind.COLLECTION -> client.getDatabase(parent.path.getValue(DATABASE)).getCollection(parent.path.getValue(COLLECTION))
      .listIndexes().map { index ->
        val keys = index.get("key", Document::class.java).toJson(COMPACT)
        DataNode(NodeKind.KEY, index.getString("name"), parent.path, keys + if (index.getBoolean("unique", false)) " unique" else "", leaf = true)
      }.toList()
    else -> emptyList()
  }

  override fun previewQuery(node: DataNode): String? {
    if (node.kind != NodeKind.COLLECTION && node.kind != NodeKind.VIEW) return null
    current = node.path.getValue(DATABASE)
    return "${MongoCommand.collectionRef(node.path.getValue(COLLECTION))}.find({}).limit(${PREVIEW_ROWS})"
  }

  override fun execute(text: String): QueryResult {
    val start = System.nanoTime()
    fun elapsed() = (System.nanoTime() - start) / 1_000_000
    val command = MongoCommand.parse(text)
    if (command is MongoCommand.Use) {
      current = command.database
      return QueryResult.Message(DataBundle.message("mongo.use", current), elapsed())
    }
    val database = client.getDatabase(current)
    return when (command) {
      is MongoCommand.Use -> error("Not reached")
      is MongoCommand.RunCommand -> {
        val target = if (command.admin) client.getDatabase(ADMIN) else database
        documents(listOf(target.runCommand(command.document)), false, elapsed())
      }
      is MongoCommand.CollectionCall -> call(database, command, ::elapsed)
      is MongoCommand.DatabaseCall -> databaseCall(database, command, ::elapsed)
      is MongoCommand.Show -> show(database, command.what, ::elapsed)
      is MongoCommand.Value -> QueryResult.Message(show(command.value) ?: "null", elapsed())
    }
  }

  /** `show dbs`, `show collections` and `show users`. */
  private fun show(database: MongoDatabase, what: String, elapsed: () -> Long): QueryResult = when (what) {
    "dbs", "databases" -> {
      val rows = client.listDatabases().map { listOf(it.getString("name"), show(it.toBsonDocument()["sizeOnDisk"]), show(it.toBsonDocument()["empty"])) }.toList()
      QueryResult.Table(listOf("name", "sizeOnDisk", "empty"), rows, false, elapsed())
    }
    "collections", "tables" -> QueryResult.Table(listOf("name"), database.listCollectionNames().toList().sorted().map { listOf(it) }, false, elapsed())
    "users" -> documents(users(database), false, elapsed())
    else -> throw IllegalArgumentException(DataBundle.message("mongo.error.method", "show $what"))
  }

  private fun users(database: MongoDatabase): List<BsonDocument> =
    database.runCommand(BsonDocument("usersInfo", org.bson.BsonInt32(1)), BsonDocument::class.java).getArray("users").map { it.asDocument() }

  /** The calls on `db` itself, for example `db.getCollectionNames()` or `db.currentOp()`. */
  private fun databaseCall(database: MongoDatabase, command: MongoCommand.DatabaseCall, elapsed: () -> Long): QueryResult {
    val args = command.args
    val admin = client.getDatabase(ADMIN)
    return when (command.method) {
      "getName" -> QueryResult.Message(current, elapsed())
      "getCollectionNames" -> QueryResult.Table(listOf("name"), database.listCollectionNames().toList().sorted().map { listOf(it) }, false, elapsed())
      "getCollectionInfos" -> documents(database.listCollections(BsonDocument::class.java).toList(), false, elapsed())
      "stats" -> documents(listOf(database.runCommand(BsonDocument("dbStats", org.bson.BsonInt32(1)), BsonDocument::class.java)), false, elapsed())
      "createCollection" -> {
        val name = args.getOrNull(0)?.asString()?.value ?: throw IllegalArgumentException(DataBundle.message("mongo.error.method", command.method))
        val create = BsonDocument("create", org.bson.BsonString(name))
        args.getOrNull(1)?.asDocument()?.forEach { (key, value) -> create[key] = value }
        database.runCommand(create)
        QueryResult.Message(DataBundle.message("mongo.collection.created", name), elapsed())
      }
      "dropDatabase" -> {
        database.drop()
        QueryResult.Message(DataBundle.message("mongo.database.dropped", current), elapsed())
      }
      "getUsers" -> documents(users(database), false, elapsed())
      "currentOp" -> {
        val request = BsonDocument("currentOp", org.bson.BsonInt32(1))
        args.getOrNull(0)?.asDocument()?.forEach { (key, value) -> request[key] = value }
        documents(admin.runCommand(request, BsonDocument::class.java).getArray("inprog").map { it.asDocument() }, true, elapsed())
      }
      "killOp" -> {
        val op = args.getOrNull(0) ?: throw IllegalArgumentException(DataBundle.message("mongo.error.method", command.method))
        admin.runCommand(BsonDocument("killOp", org.bson.BsonInt32(1)).append("op", op))
        QueryResult.Message(DataBundle.message("mongo.killed", show(op).orEmpty()), elapsed())
      }
      "serverStatus" -> documents(listOf(admin.runCommand(BsonDocument("serverStatus", org.bson.BsonInt32(1)), BsonDocument::class.java)), false, elapsed())
      "version" -> QueryResult.Message(admin.runCommand(Document("buildInfo", 1)).getString("version"), elapsed())
      else -> throw IllegalArgumentException(DataBundle.message("mongo.error.method", command.method))
    }
  }

  private fun countOptions() = com.mongodb.client.model.CountOptions().apply { if (maxTimeMillis > 0) maxTime(maxTimeMillis, TimeUnit.MILLISECONDS) }

  private fun call(database: MongoDatabase, command: MongoCommand.CollectionCall, elapsed: () -> Long): QueryResult {
    val collection = database.getCollection(command.collection, BsonDocument::class.java)
    val args = command.args
    fun arg(i: Int): BsonDocument = args.getOrNull(i)?.asDocument() ?: BsonDocument()
    val limit = command.modifiers["limit"]?.asNumber()?.intValue()
    return when (command.method) {
      "find" -> {
        if (command.modifiers.keys.any { it in COUNT_MODIFIERS }) {
          return QueryResult.Message(collection.countDocuments(arg(0), countOptions()).toString(), elapsed())
        }
        val find = collection.find(arg(0)).projection((command.modifiers["projection"] ?: args.getOrNull(1))?.asDocument())
        if (maxTimeMillis > 0) find.maxTime(maxTimeMillis, TimeUnit.MILLISECONDS)
        command.modifiers["sort"]?.let { find.sort(it.asDocument()) }
        command.modifiers["skip"]?.let { find.skip(it.asNumber().intValue()) }
        find.limit(minOf(limit ?: MAX_ROWS + 1, MAX_ROWS + 1))
        documents(find.toList(), true, elapsed(), command.collection)
      }
      "findOne" -> {
        val find = collection.find(arg(0)).projection(args.getOrNull(1)?.asDocument())
        if (maxTimeMillis > 0) find.maxTime(maxTimeMillis, TimeUnit.MILLISECONDS)
        documents(listOfNotNull(find.first()), false, elapsed(), command.collection)
      }
      "aggregate" -> {
        val pipeline = args.getOrNull(0)?.asArray()?.map { it.asDocument() } ?: emptyList()
        val aggregate = collection.aggregate(pipeline)
        if (maxTimeMillis > 0) aggregate.maxTime(maxTimeMillis, TimeUnit.MILLISECONDS)
        documents(aggregate.take(MAX_ROWS + 1), true, elapsed())
      }
      "countDocuments", "count" -> QueryResult.Message(collection.countDocuments(arg(0), countOptions()).toString(), elapsed())
      "estimatedDocumentCount" -> QueryResult.Message(collection.estimatedDocumentCount().toString(), elapsed())
      "distinct" -> {
        val distinct = collection.distinct(args[0].asString().value, arg(1), BsonValue::class.java)
        if (maxTimeMillis > 0) distinct.maxTime(maxTimeMillis, TimeUnit.MILLISECONDS)
        val values = distinct.take(MAX_ROWS + 1)
        QueryResult.Table(listOf("value"), values.take(MAX_ROWS).map { listOf(show(it)) }, values.size > MAX_ROWS, elapsed())
      }
      "insertOne" -> {
        val result = collection.insertOne(arg(0))
        QueryResult.Message(DataBundle.message("mongo.inserted", 1, show(result.insertedId).orEmpty()), elapsed())
      }
      "insertMany" -> {
        val result = collection.insertMany(args[0].asArray().map { it.asDocument() })
        QueryResult.Message(DataBundle.message("mongo.inserted", result.insertedIds.size, ""), elapsed())
      }
      "updateOne", "updateMany" -> {
        val result = if (command.method == "updateOne") collection.updateOne(arg(0), arg(1)) else collection.updateMany(arg(0), arg(1))
        QueryResult.Message(DataBundle.message("mongo.updated", result.matchedCount, result.modifiedCount), elapsed())
      }
      "replaceOne" -> {
        val result = collection.replaceOne(arg(0), arg(1))
        QueryResult.Message(DataBundle.message("mongo.updated", result.matchedCount, result.modifiedCount), elapsed())
      }
      "deleteOne", "deleteMany" -> {
        val result = if (command.method == "deleteOne") collection.deleteOne(arg(0)) else collection.deleteMany(arg(0))
        QueryResult.Message(DataBundle.message("mongo.deleted", result.deletedCount), elapsed())
      }
      "createIndex" -> QueryResult.Message(collection.createIndex(arg(0)), elapsed())
      "getIndexes" -> documents(collection.listIndexes(BsonDocument::class.java).toList(), false, elapsed())
      "dropIndex" -> {
        val index = args.getOrNull(0) ?: throw IllegalArgumentException(DataBundle.message("mongo.error.method", command.method))
        if (index.isString) collection.dropIndex(index.asString().value) else collection.dropIndex(index.asDocument())
        QueryResult.Message(DataBundle.message("mongo.index.dropped", show(index).orEmpty()), elapsed())
      }
      "findOneAndUpdate" -> documents(listOfNotNull(collection.findOneAndUpdate(arg(0), arg(1))), false, elapsed())
      "findOneAndReplace" -> documents(listOfNotNull(collection.findOneAndReplace(arg(0), arg(1))), false, elapsed())
      "findOneAndDelete" -> documents(listOfNotNull(collection.findOneAndDelete(arg(0))), false, elapsed())
      "renameCollection" -> {
        val name = args.getOrNull(0)?.asString()?.value ?: throw IllegalArgumentException(DataBundle.message("mongo.error.method", command.method))
        collection.renameCollection(MongoNamespace(current, name))
        QueryResult.Message(DataBundle.message("mongo.renamed", command.collection, name), elapsed())
      }
      "drop" -> {
        collection.drop()
        QueryResult.Message(DataBundle.message("mongo.dropped", command.collection), elapsed())
      }
      else -> throw IllegalArgumentException(DataBundle.message("mongo.error.method", command.method))
    }
  }

  /** A table with one row for each document and one column for each top-level field. A nested value shows as JSON. */
  private fun documents(list: List<Any>, limited: Boolean, millis: Long, collection: String? = null): QueryResult.Table {
    val docs = list.take(MAX_ROWS).map { if (it is BsonDocument) it else (it as Document).toBsonDocument() }
    val columns = LinkedHashSet<String>()
    docs.forEach { columns += it.keys }
    val rows = docs.map { doc -> columns.map { name -> doc[name]?.let(::show) } }
    // A find result can change: each row is one document with its _id.
    val target = if (collection != null && ID in columns) {
      EditTarget(listOf(ID), columns - ID, mapOf(DATABASE to current, COLLECTION to collection))
    }
    else null
    return QueryResult.Table(columns.toList(), rows, limited && list.size > MAX_ROWS, millis, target)
  }

  /**
   * Changes the documents one by one with `$set` and `deleteOne`. A standalone server has no transaction, so a failed
   * edit keeps the edits before it. A cell text is read as a JSON value: `12` is a number, `true` a boolean, `{a: 1}` a
   * document. Other text is a string.
   */
  override fun applyEdits(target: EditTarget, edits: List<RowEdit>): Int {
    val collection = client.getDatabase(target.handle.getValue(DATABASE)).getCollection(target.handle.getValue(COLLECTION), BsonDocument::class.java)
    for (write in MongoEdits.writes(target, edits) { collection.find(it).first() }) {
      val count = when (write) {
        is MongoWrite.Update -> collection.updateOne(write.filter, BsonDocument("\$set", write.set)).matchedCount
        is MongoWrite.Delete -> collection.deleteOne(write.filter).deletedCount
        is MongoWrite.Insert -> {
          collection.insertOne(write.document)
          1L
        }
      }
      check(count == 1L) { DataBundle.message("edit.error.rows", count) }
    }
    return edits.size
  }

  private fun show(value: BsonValue?): String? = MongoJson.show(value)

  /** The collections of the console database, with the top-level fields of a sample of their documents. */
  override fun completionModel(): CompletionModel {
    val database = client.getDatabase(current)
    val tables = database.listCollectionNames().take(MAX_COMPLETION_COLLECTIONS).sorted().map { name ->
      val fields = LinkedHashSet<String>()
      database.getCollection(name, BsonDocument::class.java).find().limit(SAMPLE_DOCUMENTS).forEach { fields += it.keys }
      CompletionModel.TableInfo(null, name, fields.toList())
    }
    return CompletionModel(tables, METHODS)
  }

  override fun close() {
    client.close()
  }

  companion object {
    const val MAX_ROWS = 500
    const val PREVIEW_ROWS = 100
    private const val MAX_COMPLETION_COLLECTIONS = 1000
    private const val SAMPLE_DOCUMENTS = 20

    /** The collection methods that the console completion offers. */
    val METHODS: List<String> = listOf(
      "find", "findOne", "aggregate", "countDocuments", "estimatedDocumentCount", "distinct", "insertOne", "insertMany",
      "updateOne", "updateMany", "replaceOne", "deleteOne", "deleteMany", "createIndex", "drop", "getIndexes", "dropIndex",
      "findOneAndUpdate", "findOneAndReplace", "findOneAndDelete", "renameCollection", "getCollectionNames", "getCollectionInfos",
      "createCollection", "dropDatabase", "getUsers", "currentOp", "killOp", "stats", "serverStatus", "version", "forEach",
      "printjson", "print",
    )
    private const val ADMIN = "admin"
    private val COUNT_MODIFIERS = setOf("count", "itcount", "size")

    /** The query and update operators that the console completion offers in an argument. */
    val OPERATORS: List<String> = listOf(
      "\$eq", "\$ne", "\$gt", "\$gte", "\$lt", "\$lte", "\$in", "\$nin", "\$and", "\$or", "\$not", "\$exists", "\$regex",
      "\$elemMatch", "\$size", "\$set", "\$unset", "\$inc", "\$push", "\$pull", "\$addToSet", "\$match", "\$group",
      "\$project", "\$sort", "\$limit", "\$skip", "\$lookup", "\$unwind", "\$count", "\$sum", "\$avg", "\$min", "\$max",
    )
    const val DATABASE = "database"
    private const val ID = "_id"
    const val COLLECTION = "collection"
    private val SYSTEM_DATABASES = setOf("admin", "config", "local")
    private val COMPACT = JsonWriterSettings.builder().outputMode(JsonMode.RELAXED).build()
  }
}

/** One parsed console statement of the MongoDB console. */
sealed interface MongoCommand {
  data class Use(val database: String) : MongoCommand

  /** `db.runCommand({...})`, or `db.adminCommand({...})` with [admin], which runs on the `admin` database. */
  data class RunCommand(val document: BsonDocument, val admin: Boolean = false) : MongoCommand

  /** `show dbs`, `show collections` or `show users`. */
  data class Show(val what: String) : MongoCommand

  /** `db.<method>(<args>)`, a call on the database, for example `db.getCollectionNames()`. */
  data class DatabaseCall(val method: String, val args: List<BsonValue>) : MongoCommand

  /** `print(<value>)` or `printjson(<value>)` of a JSON value that is not a call. */
  data class Value(val value: BsonValue) : MongoCommand

  /**
   * `db.<collection>.<method>(<args>)` with optional `.sort()`, `.skip()`, `.limit()`, `.projection()`, `.count()` and
   * `.forEach(printjson)` after it. An empty modifier, such as `.count()`, has a null value.
   */
  data class CollectionCall(
    val collection: String,
    val method: String,
    val args: List<BsonValue>,
    val modifiers: Map<String, BsonValue>,
  ) : MongoCommand

  companion object {
    private val USE = Regex("""^use\s+(\S+)\s*;?$""")
    private val SHOW = Regex("""^show\s+(\w+)\s*;?$""", RegexOption.IGNORE_CASE)
    private val PRINT = Regex("""^(print|printjson)\s*\((.*)\)$""", RegexOption.DOT_MATCHES_ALL)
    private val MODIFIERS = setOf("sort", "skip", "limit", "toArray", "pretty", "projection", "count", "itcount", "size", "forEach")
    private val IDENTIFIER = Regex("""[A-Za-z_$][\w$]*""")

    /** The mongosh text that refers to [collection]: `db.orders`, or `db.getCollection("my-orders")` for a name that is not an identifier. */
    fun collectionRef(collection: String): String =
      if (IDENTIFIER.matches(collection)) "db.$collection" else "db.getCollection(${BsonDocument("n", org.bson.BsonString(collection)).toJson().removePrefix("{\"n\": ").removeSuffix("}")})"

    fun parse(text: String): MongoCommand {
      var source = text.trim().removeSuffix(";").trim()
      // print(...) and printjson(...) show their argument, so the console reads only the argument.
      PRINT.matchEntire(source)?.let { match ->
        source = match.groupValues[2].trim()
        if (!source.startsWith("db.")) {
          return Value(runCatching { BsonArray.parse("[$source]").values.single() }
                         .getOrElse { throw IllegalArgumentException(DataBundle.message("mongo.error.syntax", 0)) })
        }
      }
      USE.matchEntire(source)?.let { return Use(it.groupValues[1]) }
      SHOW.matchEntire(source)?.let { return Show(it.groupValues[1].lowercase()) }
      val reader = CallReader(source)
      reader.expect("db")
      reader.expect(".")
      val first = reader.identifier()
      if (first == "runCommand" || first == "adminCommand") {
        val args = reader.arguments()
        reader.end()
        return RunCommand(args.single().asDocument(), admin = first == "adminCommand")
      }
      if (first != "getCollection" && reader.next() == '(') {
        val args = reader.arguments()
        reader.end()
        return DatabaseCall(first, args)
      }
      val collection = if (first == "getCollection") {
        reader.arguments().single().asString().value
      }
      else first
      reader.expect(".")
      val method = reader.identifier()
      val args = reader.arguments()
      val modifiers = mutableMapOf<String, BsonValue>()
      while (!reader.atEnd()) {
        reader.expect(".")
        val name = reader.identifier()
        require(name in MODIFIERS) { DataBundle.message("mongo.error.method", name) }
        // forEach(printjson) takes a function. The console shows the documents in any case, so it skips the function.
        val value = if (name == "forEach") reader.skipArguments() else reader.arguments()
        modifiers[name] = value.firstOrNull() ?: BsonNull.VALUE
      }
      return CollectionCall(collection, method, args, modifiers)
    }
  }

  /** Reads `name(arg, arg)` parts. Each argument is relaxed JSON; the BSON JSON reader also takes unquoted keys and `ObjectId(...)`. */
  private class CallReader(private val text: String) {
    private var pos = 0

    private fun skipSpace() {
      while (pos < text.length && text[pos].isWhitespace()) pos++
    }

    fun atEnd(): Boolean {
      skipSpace()
      return pos >= text.length
    }

    fun end() = require(atEnd()) { DataBundle.message("mongo.error.syntax", pos) }

    fun expect(token: String) {
      skipSpace()
      require(text.startsWith(token, pos)) { DataBundle.message("mongo.error.syntax", pos) }
      pos += token.length
    }

    fun identifier(): String {
      skipSpace()
      val match = IDENTIFIER.matchAt(text, pos) ?: throw IllegalArgumentException(DataBundle.message("mongo.error.syntax", pos))
      pos += match.value.length
      return match.value
    }

    /** The next character after the spaces, or null at the end. */
    fun next(): Char? {
      skipSpace()
      return text.getOrNull(pos)
    }

    /** Skips `(...)` without reading it as JSON, and gives no arguments. */
    fun skipArguments(): List<BsonValue> {
      expect("(")
      pos = matching(pos - 1) + 1
      return emptyList()
    }

    fun arguments(): List<BsonValue> {
      expect("(")
      val close = matching(pos - 1)
      val inner = text.substring(pos, close).trim()
      pos = close + 1
      if (inner.isEmpty()) return emptyList()
      // Wrap the arguments in an array, so the JSON reader parses them in one pass.
      return BsonArray.parse("[$inner]").values.toList()
    }

    /** The index of the `)` that closes the `(` at [open]. Strings and nested brackets are skipped. */
    private fun matching(open: Int): Int {
      var depth = 0
      var i = open
      while (i < text.length) {
        when (val c = text[i]) {
          '"', '\'' -> {
            i++
            while (i < text.length && text[i] != c) {
              if (text[i] == '\\') i++
              i++
            }
          }
          '(', '[', '{' -> depth++
          ')', ']', '}' -> {
            depth--
            if (depth == 0) return i
          }
        }
        i++
      }
      throw IllegalArgumentException(DataBundle.message("mongo.error.syntax", open))
    }
  }
}
