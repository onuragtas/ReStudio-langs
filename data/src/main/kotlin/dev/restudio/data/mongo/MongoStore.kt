package dev.restudio.data.mongo

import com.mongodb.client.MongoClient
import dev.restudio.data.api.DataSession
import dev.restudio.data.ssh.TunneledSession
import org.bson.BsonDocument
import org.bson.BsonValue

/**
 * The document calls of the collection editor and the server editor. The modern driver ([MongoSession]) and the legacy
 * driver ([LegacyMongoSession]) give them. All calls block; do not call them on the EDT.
 */
interface MongoStore {
  /** Runs [command] on [database] and gives the reply. */
  fun command(database: String, command: BsonDocument): BsonDocument

  fun find(database: String, collection: String, filter: BsonDocument, projection: BsonDocument?, sort: BsonDocument?, skip: Int, limit: Int): List<BsonDocument>

  fun count(database: String, collection: String, filter: BsonDocument): Long

  /** Inserts [document]. Gives the `_id` of the new document. */
  fun insert(database: String, collection: String, document: BsonDocument): BsonValue?

  /** Replaces the first document that matches [filter]. Gives the number of matched documents. */
  fun replace(database: String, collection: String, filter: BsonDocument, document: BsonDocument): Long

  /** Deletes all documents that match [filter]. Gives the number of deleted documents. */
  fun deleteMany(database: String, collection: String, filter: BsonDocument): Long
}

/** The [MongoStore] of the modern driver. */
internal class DriverMongoStore(private val client: MongoClient) : MongoStore {
  private fun documents(database: String, collection: String) = client.getDatabase(database).getCollection(collection, BsonDocument::class.java)

  override fun command(database: String, command: BsonDocument): BsonDocument =
    client.getDatabase(database).runCommand(command, BsonDocument::class.java)

  override fun find(database: String, collection: String, filter: BsonDocument, projection: BsonDocument?, sort: BsonDocument?, skip: Int, limit: Int): List<BsonDocument> {
    val find = documents(database, collection).find(filter).skip(skip).limit(limit)
    sort?.let { find.sort(it) }
    projection?.let { find.projection(it) }
    return find.toList()
  }

  override fun count(database: String, collection: String, filter: BsonDocument): Long = documents(database, collection).countDocuments(filter)

  override fun insert(database: String, collection: String, document: BsonDocument): BsonValue? = documents(database, collection).insertOne(document).insertedId

  override fun replace(database: String, collection: String, filter: BsonDocument, document: BsonDocument): Long =
    documents(database, collection).replaceOne(filter, document).matchedCount

  override fun deleteMany(database: String, collection: String, filter: BsonDocument): Long = documents(database, collection).deleteMany(filter).deletedCount
}

/** The [MongoStore] of a MongoDB session, also through an SSH tunnel, or null for another kind of session. */
fun DataSession.mongoStore(): MongoStore? = when (this) {
  is MongoSession -> DriverMongoStore(client)
  is LegacyMongoSession -> this
  is TunneledSession -> delegate.mongoStore()
  else -> null
}
