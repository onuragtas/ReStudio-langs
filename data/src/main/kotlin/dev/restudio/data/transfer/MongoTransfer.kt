package dev.restudio.data.transfer

import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.ReplaceOneModel
import com.mongodb.client.model.ReplaceOptions
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataSession
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.mongo.MongoJson
import dev.restudio.data.mongo.MongoSession
import dev.restudio.data.schema.ColumnDef
import dev.restudio.data.schema.DdlGenerator
import dev.restudio.data.schema.SchemaReader
import dev.restudio.data.schema.TableDef
import dev.restudio.data.schema.jdbc
import dev.restudio.data.ssh.TunneledSession
import org.bson.BsonArray
import org.bson.BsonBinary
import org.bson.BsonBoolean
import org.bson.BsonDateTime
import org.bson.BsonDecimal128
import org.bson.BsonDocument
import org.bson.BsonDouble
import org.bson.BsonInt32
import org.bson.BsonInt64
import org.bson.BsonNull
import org.bson.BsonString
import org.bson.BsonType
import org.bson.BsonValue
import org.bson.types.Decimal128
import java.math.BigDecimal
import java.sql.ResultSet

/** The MongoDB session of this session, also through an SSH tunnel, or null. */
internal fun DataSession.mongo(): MongoSession? = when (this) {
  is MongoSession -> this
  is TunneledSession -> delegate.mongo()
  else -> null
}

/**
 * Copies MongoDB collections: to another MongoDB database or server, from SQL tables, and to SQL tables. A copy to SQL
 * makes one column for each top-level field. A nested document or an array goes into a JSON column. The calls block,
 * so do not call them on the EDT.
 */
class MongoTransfer(private val source: DataSession, private val target: DataSession, private val spec: TransferSpec) {
  private fun database(session: DataSession, path: Map<String, String>): MongoDatabase {
    val mongo = session.mongo() ?: error(DataBundle.message("transfer.error.kind"))
    val name = path[MongoSession.DATABASE] ?: spec.sourcePath[MongoSession.DATABASE] ?: error(DataBundle.message("transfer.error.database"))
    return mongo.client.getDatabase(name)
  }

  /** The source collections: the collections of [TransferSpec.objects], or all collections of the database. */
  private fun collections(db: MongoDatabase): List<String> = spec.objects.ifEmpty {
    db.listCollections().map { it.getString("name") to it.getString("type") }.toList()
      .filter { it.second != "view" && !it.first.startsWith("system.") }.map { it.first }.sorted()
  }

  /** Runs the copy of the source and target kinds of the sessions. */
  fun run(monitor: TransferMonitor): TransferSummary {
    val fromMongo = source.mongo() != null
    val toMongo = target.mongo() != null
    return when {
      fromMongo && toMongo -> mongoToMongo(monitor)
      fromMongo -> mongoToSql(sqlSession(target), monitor)
      toMongo -> sqlToMongo(sqlSession(source), monitor)
      else -> error(DataBundle.message("transfer.error.kind"))
    }
  }

  private fun sqlSession(session: DataSession): JdbcSession = session.jdbc() ?: error(DataBundle.message("transfer.error.kind"))

  private fun mongoToMongo(monitor: TransferMonitor): TransferSummary {
    val from = database(source, spec.sourcePath)
    val to = database(target, spec.targetPath)
    val names = collections(from)
    val items = mutableListOf<TransferItem>()
    for ((index, name) in names.withIndex()) {
      if (monitor.cancelled) return TransferSummary(items, cancelled = true)
      monitor.item(name, index, names.size)
      val collection = from.getCollection(name, BsonDocument::class.java)
      val total = runCatching { collection.estimatedDocumentCount() }.getOrDefault(-1L)
      val indexes = collection.listIndexes(BsonDocument::class.java).toList().filter { it.getString("name").value != "_id_" }
      items += write(to, name, total, monitor, { block -> collection.find().batchSize(spec.batchSize).forEach(block) }, indexes)
    }
    return TransferSummary(items)
  }

  private fun sqlToMongo(sql: JdbcSession, monitor: TransferMonitor): TransferSummary {
    val to = database(target, spec.targetPath)
    val reader = SchemaReader(sql)
    val tables = if (spec.objects.isEmpty()) reader.tables(spec.sourcePath, Int.MAX_VALUE)
    else spec.objects.map { reader.table(spec.sourcePath + (JdbcSession.TABLE to it)) }
    val ddl = DdlGenerator(sql.dialect)
    val items = mutableListOf<TransferItem>()
    for ((index, table) in tables.withIndex()) {
      if (monitor.cancelled) return TransferSummary(items, cancelled = true)
      monitor.item(table.name, index, tables.size)
      if (table.columns.isEmpty()) {
        items += TransferItem(table.name, 0, DataBundle.message("transfer.warning.no.table", table.name))
        continue
      }
      // A one-column primary key gives the document id, so a second copy can replace the documents.
      val id = table.primaryKey.singleOrNull()
      val select = "SELECT ${table.columns.joinToString(", ") { ddl.quote(it.name) }} FROM ${ddl.qualified(table.schema, table.name)}"
      items += write(to, table.name, -1, monitor, { block ->
        val connection = sql.connection
        val auto = connection.autoCommit
        try {
          if (sql.dialect == JdbcDialect.POSTGRESQL) connection.autoCommit = false
          connection.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY).use { statement ->
            statement.fetchSize = spec.batchSize
            statement.executeQuery(select).use { rows ->
              val read = TransferValues.reader(rows, sql.dialect, table.columns.map { it.type })
              while (rows.next()) {
                val document = BsonDocument()
                table.columns.forEachIndexed { i, column ->
                  val value = toBson(read(i))
                  if (column.name == id) document.append("_id", value)
                  document.append(column.name, value)
                }
                block(document)
              }
            }
          }
        }
        finally {
          if (sql.dialect == JdbcDialect.POSTGRESQL) runCatching {
            connection.rollback()
            connection.autoCommit = auto
          }
        }
      }, emptyList())
    }
    return TransferSummary(items)
  }

  /**
   * Writes the documents of [read] into the collection [name] of [to], in batches. The collection gets [indexes] when
   * the transfer makes it.
   */
  private fun write(
    to: MongoDatabase,
    name: String,
    total: Long,
    monitor: TransferMonitor,
    read: ((BsonDocument) -> Unit) -> Unit,
    indexes: List<BsonDocument>,
  ): TransferItem {
    val existing = to.listCollectionNames().into(mutableListOf()).contains(name)
    var created = false
    var written = 0L
    try {
      if (existing && spec.dropExisting) to.getCollection(name).drop()
      if (!existing || spec.dropExisting) {
        if (!spec.createTables && !existing) return TransferItem(name, 0, DataBundle.message("transfer.error.no.target", name))
        to.createCollection(name)
        created = true
        indexes.forEach { index ->
          val options = IndexOptions().name(index.getString("name").value).unique(index.getBoolean("unique", BsonBoolean.FALSE).value)
          to.getCollection(name).createIndex(index.getDocument("key"), options)
        }
      }
      else if (spec.mode == LoadMode.TRUNCATE) to.getCollection(name).deleteMany(BsonDocument())
      val collection = to.getCollection(name, BsonDocument::class.java)
      val batch = ArrayList<BsonDocument>(spec.batchSize)
      fun flush() {
        if (batch.isEmpty()) return
        if (spec.mode == LoadMode.UPSERT) {
          collection.bulkWrite(batch.map { document ->
            val id = document["_id"]
            if (id == null) com.mongodb.client.model.InsertOneModel(document)
            else ReplaceOneModel(Filters.eq("_id", id), document, ReplaceOptions().upsert(true))
          })
        }
        else collection.insertMany(batch)
        written += batch.size
        batch.clear()
        monitor.rows(written, total)
        if (monitor.cancelled) throw TransferCancelledException()
      }
      read { document ->
        batch += document
        if (batch.size >= spec.batchSize) flush()
      }
      flush()
      return TransferItem(name, written)
    }
    catch (e: Exception) {
      if (created && spec.onError == ErrorMode.ROLLBACK) runCatching { to.getCollection(name).drop() }
      val rows = if (spec.onError == ErrorMode.ROLLBACK && created) 0 else written
      return TransferItem(name, rows, if (e is TransferCancelledException) SqlTransfer.CANCELLED else SqlTransfer.message(e))
    }
  }

  private fun mongoToSql(sql: JdbcSession, monitor: TransferMonitor): TransferSummary {
    val from = database(source, spec.sourcePath)
    val reader = SchemaReader(sql)
    val schema = reader.qualifier(spec.targetPath)
    val existing = reader.tableNames(spec.targetPath)
    val names = collections(from)
    val items = mutableListOf<TransferItem>()
    for ((index, name) in names.withIndex()) {
      if (monitor.cancelled) return TransferSummary(items, cancelled = true)
      monitor.item(name, index, names.size)
      val collection = from.getCollection(name, BsonDocument::class.java)
      val found = existing.firstOrNull { it == name } ?: existing.firstOrNull { it.equals(name, ignoreCase = true) }
      var created = false
      var writer: SqlTableWriter? = null
      try {
        val inferred = inferTable(collection.find().limit(SAMPLE).into(mutableListOf()), name, schema, sql)
        created = SqlTableWriter.prepare(sql, spec, if (found != null) inferred.copy(name = found) else inferred, found != null)
        val table = if (found != null && !created) reader.table(spec.targetPath + (JdbcSession.TABLE to found)) else inferred
        val columns = table.columns.filter { column -> inferred.columns.any { it.name.equals(column.name, ignoreCase = true) } }
        if (columns.isEmpty()) {
          items += TransferItem(name, 0, DataBundle.message("transfer.error.no.columns", name))
          continue
        }
        val total = runCatching { collection.estimatedDocumentCount() }.getOrDefault(-1L)
        val current = SqlTableWriter(sql, table, columns.map { it.name }, spec, monitor, total)
        writer = current
        collection.find().batchSize(spec.batchSize).forEach { document ->
          current.add(columns.map { column -> fromBson(document.entries.firstOrNull { it.key.equals(column.name, ignoreCase = true) }?.value) })
        }
        current.finish()
        items += TransferItem(name, current.written)
      }
      catch (e: Exception) {
        writer?.fail()
        if (created && spec.onError == ErrorMode.ROLLBACK) SqlTableWriter.dropQuietly(sql, TableDef(found ?: name, schema))
        val rows = if (spec.onError == ErrorMode.KEEP) writer?.kept ?: 0 else 0
        items += TransferItem(name, rows, if (e is TransferCancelledException) SqlTransfer.CANCELLED else SqlTransfer.message(e))
      }
    }
    return TransferSummary(items)
  }

  companion object {
    /** The number of documents that give the columns of a new SQL table. */
    const val SAMPLE = 1000

    /** The SQL table of [documents]: one column for each top-level field, in the order of the first documents. */
    fun inferTable(documents: List<BsonDocument>, name: String, schema: String?, sql: JdbcSession): TableDef {
      val kinds = LinkedHashMap<String, GenericKind>()
      kinds["_id"] = GenericKind.VARCHAR
      for (document in documents) {
        for ((field, value) in document) {
          if (field == "_id") continue
          val kind = kindOf(value) ?: continue
          kinds[field] = kinds[field]?.let { merge(it, kind) } ?: kind
        }
      }
      val columns = kinds.map { (field, kind) ->
        val type = when (kind) {
          GenericKind.VARCHAR -> GenericType(kind, if (field == "_id") ID_LENGTH else TEXT_LENGTH)
          GenericKind.DECIMAL -> GenericType(kind, DECIMAL_PRECISION, DECIMAL_SCALE)
          else -> GenericType(kind)
        }
        ColumnDef(field, TypeMapping.render(type, sql.dialect), nullable = field != "_id", primaryKey = field == "_id")
      }
      return TableDef(name, schema, columns)
    }

    /** The SQL kind of a BSON value, or null for a null value, which tells nothing. */
    fun kindOf(value: BsonValue): GenericKind? = when (value.bsonType) {
      BsonType.NULL, BsonType.UNDEFINED -> null
      BsonType.INT32 -> GenericKind.INTEGER
      BsonType.INT64 -> GenericKind.BIGINT
      BsonType.DOUBLE -> GenericKind.DOUBLE
      BsonType.DECIMAL128 -> GenericKind.DECIMAL
      BsonType.BOOLEAN -> GenericKind.BOOLEAN
      BsonType.DATE_TIME -> GenericKind.TIMESTAMP
      BsonType.BINARY -> GenericKind.BLOB
      BsonType.DOCUMENT, BsonType.ARRAY -> GenericKind.JSON
      BsonType.OBJECT_ID -> GenericKind.VARCHAR
      else -> GenericKind.TEXT
    }

    /** The kind that holds the values of both kinds. */
    fun merge(a: GenericKind, b: GenericKind): GenericKind = when {
      a == b -> a
      a.isInteger && b.isInteger -> GenericKind.BIGINT
      a.isNumber && b.isNumber -> if (a == GenericKind.DECIMAL || b == GenericKind.DECIMAL) GenericKind.DECIMAL else GenericKind.DOUBLE
      a.isText && b.isText -> GenericKind.TEXT
      else -> GenericKind.TEXT
    }

    /** A plain Java value of a BSON value for a SQL column. A document or an array becomes JSON text. */
    fun fromBson(value: BsonValue?): Any? = when (value?.bsonType) {
      null, BsonType.NULL, BsonType.UNDEFINED -> null
      BsonType.INT32 -> value.asInt32().value.toLong()
      BsonType.INT64 -> value.asInt64().value
      BsonType.DOUBLE -> value.asDouble().value
      BsonType.DECIMAL128 -> value.asDecimal128().value.bigDecimalValue()
      BsonType.BOOLEAN -> value.asBoolean().value
      BsonType.STRING -> value.asString().value
      BsonType.DATE_TIME -> java.sql.Timestamp(value.asDateTime().value)
      BsonType.BINARY -> value.asBinary().data
      BsonType.OBJECT_ID -> value.asObjectId().value.toHexString()
      else -> MongoJson.show(value)
    }

    /** The BSON value of a plain Java value of a SQL column. */
    fun toBson(value: Any?): BsonValue = when (value) {
      null -> BsonNull.VALUE
      is Boolean -> BsonBoolean.valueOf(value)
      is Int -> BsonInt32(value)
      is Long -> if (value in Int.MIN_VALUE..Int.MAX_VALUE) BsonInt32(value.toInt()) else BsonInt64(value)
      is BigDecimal -> runCatching { BsonDecimal128(Decimal128(value)) }.getOrElse { BsonString(value.toPlainString()) }
      is Number -> BsonDouble(value.toDouble())
      is ByteArray -> BsonBinary(value)
      is java.sql.Time -> BsonString(value.toString())
      is java.util.Date -> BsonDateTime(value.time)
      is List<*> -> BsonArray(value.map(::toBson))
      else -> BsonString(TransferValues.text(value))
    }

    private const val ID_LENGTH = 64
    private const val TEXT_LENGTH = 255
    private const val DECIMAL_PRECISION = 38
    private const val DECIMAL_SCALE = 10
  }
}
