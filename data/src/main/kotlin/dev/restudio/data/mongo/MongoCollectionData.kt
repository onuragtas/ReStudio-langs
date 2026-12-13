package dev.restudio.data.mongo

import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.QueryResult
import org.bson.BsonArray
import org.bson.BsonDocument
import org.bson.BsonValue

/** The filter, the sort and the projection of the collection editor, as relaxed JSON. An empty text is no value. */
data class MongoQuery(val filter: String = "", val sort: String = "", val projection: String = "")

/**
 * The documents of one collection for the collection editor: pages with the total count, and the insert, the replace
 * and the delete of documents. All calls block; do not call them on the EDT.
 */
class MongoCollectionData(session: DataSession, val database: String, val collection: String) {
  private val store = session.mongoStore() ?: error(DataBundle.message("mongo.error.session"))

  /** One page. [total] is null when the count failed. */
  data class Page(val documents: List<BsonDocument>, val total: Long?, val millis: Long)

  fun page(query: MongoQuery, skip: Long, limit: Int): Page {
    val start = System.nanoTime()
    val filter = MongoJson.document(query.filter)
    val sort = query.sort.takeIf { it.isNotBlank() }?.let { MongoJson.document(it) }
    val projection = query.projection.takeIf { it.isNotBlank() }?.let { MongoJson.document(it) }
    val list = store.find(database, collection, filter, projection, sort, skip.toInt(), limit)
    val total = runCatching { store.count(database, collection, filter) }.getOrNull()
    return Page(list, total, (System.nanoTime() - start) / 1_000_000)
  }

  /** The table of a page. The rows can change when [editable] is true. */
  fun table(page: Page, editable: Boolean): QueryResult.Table =
    if (editable) MongoJson.table(page.documents, false, page.millis, database, collection)
    else MongoJson.table(page.documents, false, page.millis)

  /** Inserts the document [json]. Gives the `_id` of the new document. */
  fun insert(json: String): BsonValue? {
    return store.insert(database, collection, MongoJson.document(json))
  }

  /**
   * Replaces the document with the `_id` [id] by [json]. The new document keeps the `_id`: a different `_id` in [json]
   * is an error, because MongoDB cannot change an `_id`.
   */
  fun replace(id: BsonValue, json: String) {
    val document = MongoJson.document(json)
    document[MongoJson.ID]?.let { require(it == id) { DataBundle.message("mongo.error.id") } }
    val filter = BsonDocument(MongoJson.ID, id)
    // The panel shows a long and a whole double without their type, so the numbers that did not change get it back.
    val old = store.find(database, collection, filter, null, null, 0, 1).firstOrNull()
    val matched = store.replace(database, collection, filter, MongoTypes.align(old, document).asDocument())
    check(matched == 1L) { DataBundle.message("edit.error.rows", matched) }
  }

  /** Deletes the documents with the `_id` values [ids]. Gives the number of deleted documents. */
  fun delete(ids: List<BsonValue>): Long {
    if (ids.isEmpty()) return 0
    return store.deleteMany(database, collection, BsonDocument(MongoJson.ID, BsonDocument("\$in", BsonArray(ids))))
  }

  /** The field paths of a sample of the documents, for the query builder. A nested field has a dot path, like `address.city`. */
  fun fields(): List<String> {
    val result = LinkedHashSet<String>()
    fun walk(document: BsonDocument, prefix: String, depth: Int) {
      document.forEach { (name, value) ->
        result += prefix + name
        if (value.isDocument && depth < MAX_DEPTH) walk(value.asDocument(), "$prefix$name.", depth + 1)
      }
    }
    store.find(database, collection, BsonDocument(), null, null, 0, SAMPLE).forEach { walk(it, "", 1) }
    return result.toList()
  }

  companion object {
    private const val SAMPLE = 100
    private const val MAX_DEPTH = 3
  }
}

/** The users and the running operations of a MongoDB server. */
class MongoServerData(session: DataSession) {
  private val store = session.mongoStore() ?: error(DataBundle.message("mongo.error.session"))

  private fun admin(command: BsonDocument): BsonDocument = store.command("admin", command)

  /** The users of all databases: name, database, roles and mechanisms. */
  fun users(): QueryResult.Table {
    val start = System.nanoTime()
    val rows = allUsers().map { user ->
      val roles = user.getArray("roles", BsonArray()).joinToString(", ") {
        val role = it.asDocument()
        "${role.getString("role").value}@${role.getString("db").value}"
      }
      val mechanisms = user.getArray("mechanisms", BsonArray()).joinToString(", ") { MongoJson.show(it).orEmpty() }
      listOf(MongoJson.show(user["user"]), MongoJson.show(user["db"]), roles, mechanisms)
    }.sortedWith(compareBy({ it[1] }, { it[0] }))
    return QueryResult.Table(USER_COLUMNS, rows, false, (System.nanoTime() - start) / 1_000_000)
  }

  /** The users of all databases. MongoDB 3.x has no `forAllDBs`, so then the call asks each database. */
  private fun allUsers(): List<BsonDocument> = try {
    admin(BsonDocument("usersInfo", BsonDocument("forAllDBs", org.bson.BsonBoolean.TRUE))).getArray("users").map { it.asDocument() }
  }
  catch (e: Exception) {
    val databases = admin(BsonDocument("listDatabases", org.bson.BsonInt32(1))).getArray("databases").map { it.asDocument().getString("name").value }
    if (databases.isEmpty()) throw e
    databases.flatMap { store.command(it, BsonDocument("usersInfo", org.bson.BsonInt32(1))).getArray("users").map { user -> user.asDocument() } }
  }

  /**
   * The operations that run now. With [all], the idle connections and the system operations show too. The first column
   * is the operation id for [kill].
   */
  fun operations(all: Boolean): QueryResult.Table {
    val start = System.nanoTime()
    val request = BsonDocument("currentOp", org.bson.BsonInt32(1))
    if (all) request["\$all"] = org.bson.BsonBoolean.TRUE
    val reply = admin(request)
    val rows = reply.getArray("inprog").map { it.asDocument() }.map { op ->
      listOf(
        MongoJson.show(op["opid"]), MongoJson.show(op["active"]), MongoJson.show(op["secs_running"]), MongoJson.show(op["op"]),
        MongoJson.show(op["ns"]), MongoJson.show(op["client"]), MongoJson.show(op["desc"]), MongoJson.show(op["command"]),
      )
    }
    return QueryResult.Table(OPERATION_COLUMNS, rows, false, (System.nanoTime() - start) / 1_000_000)
  }

  /** Stops the operation with the id [opid], as the first column of [operations] shows it. */
  fun kill(opid: String) {
    admin(BsonDocument("killOp", org.bson.BsonInt32(1)).append("op", MongoJson.cell(opid)))
  }

  companion object {
    val USER_COLUMNS = listOf("user", "db", "roles", "mechanisms")
    val OPERATION_COLUMNS = listOf("opid", "active", "secs_running", "op", "ns", "client", "desc", "command")
  }
}
