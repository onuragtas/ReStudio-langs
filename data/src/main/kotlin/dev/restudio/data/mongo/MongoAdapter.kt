package dev.restudio.data.mongo

import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.MongoCredential
import com.mongodb.ServerAddress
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
import dev.restudio.data.model.TlsMode
import dev.restudio.data.model.TlsSupport
import org.bson.BsonArray
import org.bson.BsonDocument
import org.bson.BsonNull
import org.bson.BsonObjectId
import org.bson.BsonString
import org.bson.BsonValue
import org.bson.Document
import org.bson.json.JsonMode
import org.bson.json.JsonWriterSettings
import org.bson.types.ObjectId
import java.util.concurrent.TimeUnit

class MongoAdapter : DataAdapter {
  override fun connect(config: ConnectionConfig, password: String?): DataSession {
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
      builder.credential(MongoCredential.createCredential(config.user, AUTH_DATABASE, password.orEmpty().toCharArray()))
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
  }
}

/**
 * The tree shows the databases, their collections and the indexes of a collection.
 *
 * The console takes mongosh-like calls: `db.orders.find({status: "paid"}).limit(10)`, `db.orders.aggregate([...])`,
 * `db.orders.insertOne({...})`, `db.runCommand({...})`. The arguments are relaxed JSON.
 */
class MongoSession(private val client: MongoClient, private val defaultDatabase: String?) : DataSession {
  override val consoleExtension: String = "js"

  /** The database of the console. The `use <name>` command changes it. */
  private var current: String = defaultDatabase ?: "test"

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
      is MongoCommand.RunCommand -> documents(listOf(database.runCommand(command.document)), false, elapsed())
      is MongoCommand.CollectionCall -> call(database, command, ::elapsed)
    }
  }

  private fun call(database: MongoDatabase, command: MongoCommand.CollectionCall, elapsed: () -> Long): QueryResult {
    val collection = database.getCollection(command.collection, BsonDocument::class.java)
    val args = command.args
    fun arg(i: Int): BsonDocument = args.getOrNull(i)?.asDocument() ?: BsonDocument()
    val limit = command.modifiers["limit"]?.asNumber()?.intValue()
    return when (command.method) {
      "find" -> {
        val find = collection.find(arg(0)).projection(args.getOrNull(1)?.asDocument())
        command.modifiers["sort"]?.let { find.sort(it.asDocument()) }
        command.modifiers["skip"]?.let { find.skip(it.asNumber().intValue()) }
        find.limit(minOf(limit ?: MAX_ROWS + 1, MAX_ROWS + 1))
        documents(find.toList(), true, elapsed(), command.collection)
      }
      "findOne" -> documents(listOfNotNull(collection.find(arg(0)).projection(args.getOrNull(1)?.asDocument()).first()), false, elapsed(), command.collection)
      "aggregate" -> {
        val pipeline = args.getOrNull(0)?.asArray()?.map { it.asDocument() } ?: emptyList()
        documents(collection.aggregate(pipeline).take(MAX_ROWS + 1), true, elapsed())
      }
      "countDocuments", "count" -> QueryResult.Message(collection.countDocuments(arg(0)).toString(), elapsed())
      "estimatedDocumentCount" -> QueryResult.Message(collection.estimatedDocumentCount().toString(), elapsed())
      "distinct" -> {
        val values = collection.distinct(args[0].asString().value, arg(1), BsonValue::class.java).take(MAX_ROWS + 1)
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
    for (edit in edits) {
      val filter = BsonDocument(ID, idValue(edit.key[ID]))
      val count = when (edit) {
        is RowEdit.Update -> {
          val set = BsonDocument()
          edit.changes.forEach { (field, text) -> set[field] = cellValue(text) }
          collection.updateOne(filter, BsonDocument("\$set", set)).matchedCount
        }
        is RowEdit.Delete -> collection.deleteOne(filter).deletedCount
      }
      check(count == 1L) { DataBundle.message("edit.error.rows", count) }
    }
    return edits.size
  }

  private fun idValue(text: String?): BsonValue =
    if (text != null && OBJECT_ID.matches(text)) BsonObjectId(ObjectId(text)) else cellValue(text)

  private fun cellValue(text: String?): BsonValue {
    if (text == null) return BsonNull.VALUE
    return runCatching { BsonDocument.parse("{\"v\": $text}")["v"]!! }.getOrElse { BsonString(text) }
  }

  private fun show(value: BsonValue?): String? = when {
    value == null || value.isNull -> null
    value.isString -> value.asString().value
    value.isObjectId -> value.asObjectId().value.toHexString()
    value.isDocument -> value.asDocument().toJson(COMPACT)
    value.isArray -> BsonDocument("a", value.asArray()).toJson(COMPACT).removePrefix("{\"a\": ").removeSuffix("}")
    value.isInt32 -> value.asInt32().value.toString()
    value.isInt64 -> value.asInt64().value.toString()
    value.isDouble -> value.asDouble().value.toString()
    value.isBoolean -> value.asBoolean().value.toString()
    value.isDateTime -> java.time.Instant.ofEpochMilli(value.asDateTime().value).toString()
    value.isDecimal128 -> value.asDecimal128().value.toString()
    else -> BsonDocument("v", value).toJson(COMPACT).removePrefix("{\"v\": ").removeSuffix("}")
  }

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
      "updateOne", "updateMany", "replaceOne", "deleteOne", "deleteMany", "createIndex", "drop",
    )

    /** The query and update operators that the console completion offers in an argument. */
    val OPERATORS: List<String> = listOf(
      "\$eq", "\$ne", "\$gt", "\$gte", "\$lt", "\$lte", "\$in", "\$nin", "\$and", "\$or", "\$not", "\$exists", "\$regex",
      "\$elemMatch", "\$size", "\$set", "\$unset", "\$inc", "\$push", "\$pull", "\$addToSet", "\$match", "\$group",
      "\$project", "\$sort", "\$limit", "\$skip", "\$lookup", "\$unwind", "\$count", "\$sum", "\$avg", "\$min", "\$max",
    )
    private const val DATABASE = "database"
    private const val ID = "_id"
    private val OBJECT_ID = Regex("[0-9a-f]{24}")
    private const val COLLECTION = "collection"
    private val SYSTEM_DATABASES = setOf("admin", "config", "local")
    private val COMPACT = JsonWriterSettings.builder().outputMode(JsonMode.RELAXED).build()
  }
}

/** One parsed console statement of the MongoDB console. */
sealed interface MongoCommand {
  data class Use(val database: String) : MongoCommand
  data class RunCommand(val document: BsonDocument) : MongoCommand

  /** `db.<collection>.<method>(<args>)` with optional `.sort()`, `.skip()` and `.limit()` after it. */
  data class CollectionCall(
    val collection: String,
    val method: String,
    val args: List<BsonValue>,
    val modifiers: Map<String, BsonValue>,
  ) : MongoCommand

  companion object {
    private val USE = Regex("""^use\s+(\S+)\s*;?$""")
    private val IDENTIFIER = Regex("""[A-Za-z_$][\w$]*""")

    /** The mongosh text that refers to [collection]: `db.orders`, or `db.getCollection("my-orders")` for a name that is not an identifier. */
    fun collectionRef(collection: String): String =
      if (IDENTIFIER.matches(collection)) "db.$collection" else "db.getCollection(${BsonDocument("n", org.bson.BsonString(collection)).toJson().removePrefix("{\"n\": ").removeSuffix("}")})"

    fun parse(text: String): MongoCommand {
      val source = text.trim().removeSuffix(";").trim()
      USE.matchEntire(source)?.let { return Use(it.groupValues[1]) }
      val reader = CallReader(source)
      reader.expect("db")
      reader.expect(".")
      val first = reader.identifier()
      if (first == "runCommand" || first == "adminCommand") {
        val args = reader.arguments()
        reader.end()
        return RunCommand(args.single().asDocument())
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
        val value = reader.arguments()
        require(name in setOf("sort", "skip", "limit", "toArray", "pretty")) { DataBundle.message("mongo.error.method", name) }
        value.firstOrNull()?.let { modifiers[name] = it }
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
