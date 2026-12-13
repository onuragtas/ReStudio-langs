package dev.restudio.data.backup

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.mongodb.MongoBulkWriteException
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.InsertManyOptions
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataSession
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.transfer.SqlTransfer
import dev.restudio.data.transfer.TransferItem
import dev.restudio.data.transfer.TransferMonitor
import dev.restudio.data.transfer.TransferSummary
import org.bson.BsonArray
import org.bson.BsonDocument
import org.bson.BsonString
import org.bson.json.JsonMode
import org.bson.json.JsonWriterSettings
import java.io.BufferedReader
import java.io.OutputStream
import java.io.Writer
import java.nio.file.Path
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * The built-in Redis backup. The file has one JSON object on each line. The first line is a header with [FORMAT]; each
 * other line has the key, its type, its TTL in milliseconds (-1 for no TTL) and the `DUMP` payload in Base64. A restore
 * runs `RESTORE` for each line. The calls block, so do not call them on the EDT.
 */
object RedisBackup {
  const val FORMAT = "restudio-redis-backup"
  private const val VERSION = 1
  private const val PROGRESS_STEP = 100
  private const val MAX_ERRORS = 5

  class Entry(val key: String, val type: String, val ttl: Long, val dump: ByteArray)

  fun header(): String = JsonObject().apply {
    addProperty("format", FORMAT)
    addProperty("version", VERSION)
  }.toString()

  fun encode(entry: Entry): String = JsonObject().apply {
    addProperty("key", entry.key)
    addProperty("type", entry.type)
    addProperty("ttl", entry.ttl)
    addProperty("dump", Base64.getEncoder().encodeToString(entry.dump))
  }.toString()

  /** The entry of [line], or null for the header and for an empty line. */
  fun decode(line: String): Entry? {
    if (line.isBlank()) return null
    val json = JsonParser.parseString(line).asJsonObject
    if (json.has("format")) return null
    return Entry(json.get("key").asString, json.get("type")?.asString.orEmpty(), json.get("ttl")?.asLong ?: -1L,
                 Base64.getDecoder().decode(json.get("dump").asString))
  }

  /** Writes [keys] of [session] to [out]. A key that does not exist any more is skipped. */
  fun write(session: DataSession, keys: List<String>, out: Writer, monitor: TransferMonitor): TransferSummary {
    monitor.item(DataBundle.message("transfer.redis.keys", keys.size), 0, 1)
    out.write(header())
    out.write("\n")
    var written = 0L
    var skipped = 0L
    for ((index, key) in keys.withIndex()) {
      if (monitor.cancelled) return TransferSummary(listOf(TransferItem(DataBundle.message("backup.redis.item"), written, skipped = skipped)), cancelled = true)
      val dump = session.command(listOf("DUMP", key)) as? ByteArray
      if (dump == null) {
        skipped++
        continue
      }
      val ttl = session.command(listOf("PTTL", key)) as? Long ?: -1L
      val type = session.command(listOf("TYPE", key)).let { if (it is ByteArray) String(it) else it?.toString().orEmpty() }
      out.write(encode(Entry(key, type, if (ttl > 0) ttl else -1L, dump)))
      out.write("\n")
      written++
      if (index % PROGRESS_STEP == 0) monitor.rows(index.toLong(), keys.size.toLong())
    }
    return TransferSummary(listOf(TransferItem(DataBundle.message("backup.redis.item"), written, skipped = skipped)))
  }

  /**
   * Restores the keys of [input] into [session]. With [replace], a key that exists gets the value of the file; without
   * it, such a key is skipped.
   */
  fun restore(session: DataSession, input: BufferedReader, replace: Boolean, monitor: TransferMonitor): TransferSummary {
    monitor.item(DataBundle.message("backup.redis.item"), 0, 1)
    var restored = 0L
    var skipped = 0L
    val errors = mutableListOf<String>()
    var cancelled = false
    for (line in input.lineSequence()) {
      if (monitor.cancelled) {
        cancelled = true
        break
      }
      val entry = decode(line) ?: continue
      val args = mutableListOf<Any>("RESTORE", entry.key, entry.ttl.coerceAtLeast(0L).toString(), entry.dump)
      if (replace) args += "REPLACE"
      try {
        session.command(args)
        restored++
      }
      catch (e: Exception) {
        if (e.message?.contains("BUSYKEY") == true) skipped++ else errors += "${entry.key}: ${SqlTransfer.message(e)}"
      }
      if ((restored + skipped) % PROGRESS_STEP == 0L) monitor.rows(restored + skipped, -1)
    }
    val error = errors.takeIf { it.isNotEmpty() }?.let { DataBundle.message("transfer.redis.errors", it.size, it.take(MAX_ERRORS).joinToString("\n")) }
    return TransferSummary(listOf(TransferItem(DataBundle.message("backup.redis.item"), restored, error, skipped)), cancelled)
  }
}

/**
 * The built-in MongoDB backup: a ZIP file. `manifest.json` has the database and the collections. For each collection,
 * `collections/<n>.jsonl` has one document on each line in canonical Extended JSON, and `collections/<n>.indexes.json`
 * has the index definitions. The calls block, so do not call them on the EDT.
 */
object MongoBackup {
  const val FORMAT = "restudio-mongo-backup"
  private const val MANIFEST = "manifest.json"
  private const val BATCH = 1000
  private val CANONICAL: JsonWriterSettings = JsonWriterSettings.builder().outputMode(JsonMode.EXTENDED).build()

  private fun data(index: Int) = "collections/$index.jsonl"
  private fun indexes(index: Int) = "collections/$index.indexes.json"

  /** Writes [names] of [db] to [out]. An empty list is all collections of the database, without the views. */
  fun write(db: MongoDatabase, names: List<String>, out: OutputStream, monitor: TransferMonitor): TransferSummary {
    val collections = names.ifEmpty {
      db.listCollections().map { it.getString("name") to it.getString("type") }.toList()
        .filter { it.second != "view" && !it.first.startsWith("system.") }.map { it.first }.sorted()
    }
    val items = mutableListOf<TransferItem>()
    ZipOutputStream(out).use { zip ->
      val manifest = BsonDocument("format", BsonString(FORMAT)).append("database", BsonString(db.name))
        .append("collections", BsonArray(collections.map { BsonString(it) }))
      zip.putNextEntry(ZipEntry(MANIFEST))
      zip.write(manifest.toJson(CANONICAL).toByteArray())
      zip.closeEntry()
      val writer = zip.writer()
      for ((index, name) in collections.withIndex()) {
        if (monitor.cancelled) return TransferSummary(items, cancelled = true)
        monitor.item(name, index, collections.size)
        val collection = db.getCollection(name, BsonDocument::class.java)
        val total = runCatching { collection.estimatedDocumentCount() }.getOrDefault(-1L)
        zip.putNextEntry(ZipEntry(data(index)))
        var rows = 0L
        for (document in collection.find().batchSize(BATCH)) {
          writer.write(document.toJson(CANONICAL))
          writer.write("\n")
          rows++
          if (rows % BATCH == 0L) {
            writer.flush()
            monitor.rows(rows, total)
            if (monitor.cancelled) break
          }
        }
        writer.flush()
        zip.closeEntry()
        val specs = collection.listIndexes(BsonDocument::class.java).toList().filter { it.getString("name").value != "_id_" }
        zip.putNextEntry(ZipEntry(indexes(index)))
        zip.write(BsonArray(specs).let { BsonDocument("indexes", it).toJson(CANONICAL) }.toByteArray())
        zip.closeEntry()
        items += TransferItem(name, rows)
      }
    }
    return TransferSummary(items, cancelled = monitor.cancelled)
  }

  /** The database name in the manifest of [file]. */
  fun database(file: Path): String? = ZipFile(file.toFile()).use { zip -> manifest(zip).getString("database", BsonString("")).value.ifEmpty { null } }

  private fun manifest(zip: ZipFile): BsonDocument {
    val entry = zip.getEntry(MANIFEST) ?: error(DataBundle.message("backup.error.format"))
    val manifest = BsonDocument.parse(zip.getInputStream(entry).bufferedReader().readText())
    check(manifest.getString("format", BsonString("")).value == FORMAT) { DataBundle.message("backup.error.format") }
    return manifest
  }

  /**
   * Restores the collections of [file] into [db]. With [drop], each collection is dropped first. Without it, a document
   * with an `_id` that the collection has already is an error of that collection.
   */
  fun restore(db: MongoDatabase, file: Path, drop: Boolean, monitor: TransferMonitor): TransferSummary {
    val items = mutableListOf<TransferItem>()
    ZipFile(file.toFile()).use { zip ->
      val names = manifest(zip).getArray("collections").map { it.asString().value }
      val existing = db.listCollectionNames().into(mutableSetOf())
      for ((index, name) in names.withIndex()) {
        if (monitor.cancelled) return TransferSummary(items, cancelled = true)
        monitor.item(name, index, names.size)
        val collection = db.getCollection(name, BsonDocument::class.java)
        if (drop) collection.drop()
        // An empty collection gets no insert, so it is made here.
        if (drop || name !in existing) runCatching { db.createCollection(name) }
        var rows = 0L
        var error: String? = null
        val batch = mutableListOf<BsonDocument>()
        fun flush() {
          if (batch.isEmpty()) return
          try {
            collection.insertMany(batch, InsertManyOptions().ordered(false))
            rows += batch.size
          }
          catch (e: MongoBulkWriteException) {
            rows += e.writeResult.insertedCount
            if (error == null) error = SqlTransfer.message(e)
          }
          batch.clear()
          monitor.rows(rows, -1)
        }
        zip.getEntry(data(index))?.let { entry ->
          zip.getInputStream(entry).bufferedReader().useLines { lines ->
            for (line in lines) {
              if (line.isBlank()) continue
              batch += BsonDocument.parse(line)
              if (batch.size >= BATCH) flush()
              if (monitor.cancelled) break
            }
          }
        }
        flush()
        zip.getEntry(indexes(index))?.let { entry ->
          val specs = BsonDocument.parse(zip.getInputStream(entry).bufferedReader().readText()).getArray("indexes")
            .map { spec -> spec.asDocument().clone().also { it.remove("v"); it.remove("ns") } }
          if (specs.isNotEmpty()) {
            runCatching { db.runCommand(BsonDocument("createIndexes", BsonString(name)).append("indexes", BsonArray(specs))) }
              .onFailure { if (error == null) error = SqlTransfer.message(it) }
          }
        }
        items += TransferItem(name, rows, error)
      }
    }
    return TransferSummary(items, cancelled = monitor.cancelled)
  }
}

/** The help of the built-in SQL restore: the tables that a SQL file makes, and the statements that drop them first. */
object SqlCleaner {
  private val CREATE = Regex("""^\s*CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?((?:(?:"[^"]+"|`[^`]+`|\[[^\]]+]|[\w$]+)\.)*(?:"[^"]+"|`[^`]+`|\[[^\]]+]|[\w$]+))""",
                             RegexOption.IGNORE_CASE)

  /** The names of the tables that the statements of [input] make, in the order of the file. The names keep their quotes. */
  fun tables(input: BufferedReader): List<String> = input.lineSequence().mapNotNull { CREATE.find(it)?.groupValues?.get(1) }.distinct().toList()

  /** The statements that drop [tables] in the reverse order of the file, so a table goes before the tables that it refers to. */
  fun dropStatements(tables: List<String>, dialect: JdbcDialect): List<String> {
    val drops = tables.asReversed().map { name ->
      when (dialect) {
        JdbcDialect.POSTGRESQL -> "DROP TABLE IF EXISTS $name CASCADE"
        JdbcDialect.ORACLE -> "DROP TABLE $name CASCADE CONSTRAINTS"
        else -> "DROP TABLE IF EXISTS $name"
      }
    }
    return if (dialect == JdbcDialect.MYSQL) listOf("SET FOREIGN_KEY_CHECKS = 0") + drops + "SET FOREIGN_KEY_CHECKS = 1" else drops
  }
}
