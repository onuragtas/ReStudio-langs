package dev.restudio.data.transfer

import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataSession
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.WriteDecision
import dev.restudio.data.model.WriteGuard
import dev.restudio.data.redis.redis
import dev.restudio.data.schema.DdlGenerator
import dev.restudio.data.schema.SchemaReader
import dev.restudio.data.schema.jdbc
import dev.restudio.data.mongo.MongoSession

/** The entry of all transfers: it picks the copy for the kinds of the source and the target. */
object Transfers {
  enum class Family { SQL, REDIS, MONGO, OTHER }

  fun family(kind: DataKind): Family = when (kind) {
    DataKind.POSTGRESQL, DataKind.MYSQL, DataKind.SQLITE, DataKind.ORACLE, DataKind.SQLSERVER -> Family.SQL
    DataKind.REDIS -> Family.REDIS
    DataKind.MONGODB -> Family.MONGO
    else -> Family.OTHER
  }

  /** True when a transfer can copy from a connection of [source] to a connection of [target]. */
  fun compatible(source: DataKind, target: DataKind): Boolean {
    val from = family(source)
    val to = family(target)
    return when (from) {
      Family.SQL, Family.MONGO -> to == Family.SQL || to == Family.MONGO
      Family.REDIS -> to == Family.REDIS
      Family.OTHER -> false
    }
  }

  /**
   * Runs [spec] from [source] to [target]. The write rules of [targetConfig] apply: a read-only target stops the
   * transfer. The question of a target that asks first is the job of the caller. A move of Redis keys also writes to
   * the source, so the rules of [sourceConfig] apply too.
   */
  fun run(
    spec: TransferSpec,
    source: DataSession,
    target: DataSession,
    targetConfig: ConnectionConfig?,
    monitor: TransferMonitor = TransferMonitor.NONE,
    sourceConfig: ConnectionConfig? = null,
  ): TransferSummary {
    check(WriteGuard.decide(targetConfig, write = true) != WriteDecision.DENY) { DataBundle.message("connection.write.denied", targetConfig?.name.orEmpty()) }
    if (spec.move) {
      check(WriteGuard.decide(sourceConfig, write = true) != WriteDecision.DENY) { DataBundle.message("connection.write.denied", sourceConfig?.name.orEmpty()) }
    }
    val sourceSql = source.jdbc()
    val targetSql = target.jdbc()
    return when {
      sourceSql != null && targetSql != null -> SqlTransfer(sourceSql, targetSql, spec).let { it.run(it.plan(), monitor) }
      source.redis() != null && target.redis() != null -> RedisTransfer(source, target, spec).run(monitor)
      source.mongo() != null || target.mongo() != null -> MongoTransfer(source, target, spec).run(monitor)
      else -> error(DataBundle.message("transfer.error.kind"))
    }
  }

  /** The DDL that [spec] runs on the target, as text, or a note when the copy makes no SQL table. */
  fun preview(spec: TransferSpec, source: DataSession, target: DataSession): String {
    val sourceSql = source.jdbc()
    val targetSql = target.jdbc()
    return when {
      sourceSql != null && targetSql != null -> SqlTransfer(sourceSql, targetSql, spec).plan().ddlText().ifBlank { DataBundle.message("transfer.preview.none") }
      targetSql != null && source.mongo() != null -> {
        val db = source.mongo()!!.client.getDatabase(spec.sourcePath.getValue(MongoSession.DATABASE))
        val names = spec.objects.ifEmpty { db.listCollectionNames().into(mutableListOf()).filterNot { it.startsWith("system.") }.sorted() }
        val schema = SchemaReader(targetSql).qualifier(spec.targetPath)
        val ddl = DdlGenerator(targetSql.dialect)
        names.joinToString("\n") { name ->
          val documents = db.getCollection(name, org.bson.BsonDocument::class.java).find().limit(MongoTransfer.SAMPLE).into(mutableListOf())
          ddl.createTable(MongoTransfer.inferTable(documents, name, schema, targetSql)).text()
        }
      }
      else -> DataBundle.message("transfer.preview.none")
    }
  }
}
