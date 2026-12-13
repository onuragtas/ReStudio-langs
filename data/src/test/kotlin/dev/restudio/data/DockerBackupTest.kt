package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.DataSession
import dev.restudio.data.backup.BackupFileKind
import dev.restudio.data.backup.BackupFiles
import dev.restudio.data.backup.BackupMethod
import dev.restudio.data.backup.BackupMonitor
import dev.restudio.data.backup.BackupRequest
import dev.restudio.data.backup.BackupResult
import dev.restudio.data.backup.Backups
import dev.restudio.data.backup.NativeTool
import dev.restudio.data.backup.RestoreRequest
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import dev.restudio.data.mongo.MongoSession
import org.bson.Document
import org.bson.types.Decimal128
import java.nio.file.Files
import java.nio.file.Path

/**
 * Backups and restores with real servers in Docker: PostgreSQL and MySQL with the built-in method, PostgreSQL with
 * `pg_dump`, `pg_restore` and `psql` when they are on this computer, and the built-in Redis and MongoDB formats. It runs
 * only with `-Prestudio.data.docker=true`. It starts its own containers and removes them.
 */
class DockerBackupTest : BasePlatformTestCase() {
  private val monitor = object : BackupMonitor {}
  private lateinit var folder: Path

  override fun setUp() {
    super.setUp()
    folder = Files.createTempDirectory("restudio-backup-test")
  }

  fun `test PostgreSQL built-in and native`() {
    if (!DockerSupport.enabled) return
    val port = DockerSupport.freePort()
    DockerSupport.cleanup(listOf(POSTGRES)) {
      DockerSupport.docker("run", "-d", "--name", POSTGRES, "-p", "127.0.0.1:$port:5432", "-e", "POSTGRES_PASSWORD=secret", "-e", "POSTGRES_DB=shop", "postgres:17")
      val config = ConnectionConfig().apply { kind = DataKind.POSTGRESQL; this.port = port; database = "shop"; user = "postgres"; host = "127.0.0.1" }
      connect(config, "secret", port).use { pg ->
        TransferScenario.fillShop(pg, JdbcDialect.POSTGRESQL)
        val public = mapOf(JdbcSession.SCHEMA to "public")
        val sql = folder.resolve("shop.sql.gz")
        val built = ok(Backups.backup(BackupRequest(config, public, emptyList(), sql, BackupMethod.BUILT_IN, compress = true), pg, "secret", monitor))
        assertEquals(Backups.BUILT_IN, built.method)
        pg.execute("CREATE SCHEMA restored")
        val restore = RestoreRequest(config, mapOf(JdbcSession.SCHEMA to "restored"), sql, BackupMethod.BUILT_IN, clean = true)
        ok(Backups.restore(restore, pg, "secret", monitor))
        TransferScenario.checkShop(pg, "restored.")
        // "Clean" drops the tables of the file first, so a second restore works.
        ok(Backups.restore(restore, pg, "secret", monitor))
        TransferScenario.checkShop(pg, "restored.")
        // In one transaction, a failed restore leaves no table.
        pg.execute("CREATE SCHEMA failed")
        pg.execute("CREATE TABLE failed.orders (id int)")
        val failed = Backups.restore(restore.copy(path = mapOf(JdbcSession.SCHEMA to "failed"), clean = false), pg, "secret", monitor)
        assertFalse(failed.ok)
        assertEquals("0", count(pg, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'failed' AND table_name = 'customers'"))

        val native = Backups.locator().find(NativeTool.PG_DUMP)
        if (native == null || Backups.locator().find(NativeTool.PG_RESTORE) == null || Backups.locator().find(NativeTool.PSQL) == null) {
          println("DockerBackupTest: pg_dump, pg_restore or psql is not on this computer, so the native PostgreSQL path is not tested")
          return@cleanup
        }
        // psql loads the built-in SQL file into another schema.
        pg.execute("CREATE SCHEMA by_psql")
        val psql = ok(Backups.restore(restore.copy(path = mapOf(JdbcSession.SCHEMA to "by_psql"), method = BackupMethod.NATIVE), pg, "secret", monitor))
        assertTrue(psql.method, psql.method.startsWith("psql"))
        TransferScenario.checkShop(pg, "by_psql.")

        val archive = folder.resolve("shop.dump")
        val dumped = ok(Backups.backup(BackupRequest(config, public, emptyList(), archive, BackupMethod.AUTO), pg, "secret", monitor))
        assertTrue(dumped.method, dumped.method.startsWith("pg_dump"))
        assertEquals(BackupFileKind.PG_ARCHIVE, BackupFiles.detect(archive).kind)
        pg.execute("DROP TABLE public.orders")
        pg.execute("UPDATE public.customers SET name = 'changed'")
        val restored = ok(Backups.restore(RestoreRequest(config, public, archive, BackupMethod.AUTO, clean = true), pg, "secret", monitor))
        assertTrue(restored.method, restored.method.startsWith("pg_restore"))
        TransferScenario.checkShop(pg)
        // The built-in method cannot read the archive of pg_dump.
        assertTrue(runCatching { Backups.restore(RestoreRequest(config, public, archive, BackupMethod.BUILT_IN), pg, "secret", monitor) }.isFailure)
        // A wrong password fails in the tool, and the tool output goes into the log.
        val wrong = Backups.backup(BackupRequest(config, public, emptyList(), folder.resolve("wrong.dump"), BackupMethod.NATIVE), pg, "bad", monitor)
        assertFalse(wrong.ok)
        assertTrue(wrong.log.joinToString("\n"), wrong.log.any { it.contains("password", ignoreCase = true) })
      }
    }
  }

  fun `test MySQL built-in and a read-only target`() {
    if (!DockerSupport.enabled) return
    val port = DockerSupport.freePort()
    DockerSupport.cleanup(listOf(MYSQL)) {
      DockerSupport.docker("run", "-d", "--name", MYSQL, "-p", "127.0.0.1:$port:3306", "-e", "MYSQL_ROOT_PASSWORD=secret", "-e", "MYSQL_DATABASE=shop", "mysql:8.4")
      val config = ConnectionConfig().apply { kind = DataKind.MYSQL; this.port = port; database = "shop"; user = "root"; host = "127.0.0.1" }
      connect(config, "secret", port).use { mysql ->
        TransferScenario.fillShop(mysql, JdbcDialect.MYSQL)
        val file = folder.resolve("shop.sql")
        ok(Backups.backup(BackupRequest(config, mapOf(JdbcSession.CATALOG to "shop"), emptyList(), file, BackupMethod.AUTO), mysql, "secret", monitor))
        mysql.execute("CREATE DATABASE restored")
        val restore = RestoreRequest(config, mapOf(JdbcSession.CATALOG to "restored"), file, BackupMethod.BUILT_IN, clean = true)
        ok(Backups.restore(restore, mysql, "secret", monitor))
        TransferScenario.checkShop(mysql, "restored.")
        ok(Backups.restore(restore, mysql, "secret", monitor))
        TransferScenario.checkShop(mysql, "restored.")
        // A read-only connection blocks the restore.
        val readOnly = config.copy().apply { this.readOnly = true }
        assertTrue(runCatching { Backups.restore(restore.copy(config = readOnly), mysql, "secret", monitor) }.isFailure)
        if (Backups.locator().find(NativeTool.MYSQLDUMP) == null) println("DockerBackupTest: mysqldump is not on this computer, so the native MySQL path is not tested")
      }
    }
  }

  fun `test Redis built-in round trip`() {
    if (!DockerSupport.enabled) return
    val port = DockerSupport.freePort()
    DockerSupport.cleanup(listOf(REDIS)) {
      DockerSupport.docker("run", "-d", "--name", REDIS, "-p", "127.0.0.1:$port:6379", "redis:8")
      val config = ConnectionConfig().apply { kind = DataKind.REDIS; this.port = port }
      connect(config, null, port).use { redis ->
        fun cmd(vararg args: String) = redis.command(args.toList())
        fun text(value: Any?) = (value as? ByteArray)?.let { String(it) } ?: value
        cmd("SET", "a:1", "x", "EX", "1000")
        cmd("HSET", "a:h", "f", "v")
        cmd("RPUSH", "a:l", "1", "2")
        cmd("ZADD", "a:z", "1.5", "m")
        cmd("SET", "b:1", "y")
        val file = folder.resolve("redis.jsonl.gz")
        val backup = ok(Backups.backup(BackupRequest(config, emptyMap(), emptyList(), file, BackupMethod.AUTO, compress = true, pattern = "a:*"), redis, null, monitor))
        assertEquals(Backups.BUILT_IN, backup.method)
        assertEquals(4L, backup.rows)
        assertEquals(BackupFileKind.REDIS_LINES, BackupFiles.detect(file).kind)
        cmd("FLUSHDB")
        val restore = RestoreRequest(config, emptyMap(), file)
        assertEquals(4L, ok(Backups.restore(restore, redis, null, monitor)).rows)
        assertTrue((cmd("PTTL", "a:1") as Long) in 1..1_000_000)
        assertEquals("v", text(cmd("HGET", "a:h", "f")))
        assertEquals(2L, cmd("LLEN", "a:l"))
        assertEquals(-1L, cmd("PTTL", "a:h"))
        assertNull(cmd("GET", "b:1"))
        // Without "replace" the keys that exist stay.
        cmd("SET", "a:1", "changed")
        assertEquals(0L, ok(Backups.restore(restore, redis, null, monitor)).rows)
        assertEquals("changed", text(cmd("GET", "a:1")))
        assertEquals(4L, ok(Backups.restore(restore.copy(clean = true), redis, null, monitor)).rows)
        assertEquals("x", text(cmd("GET", "a:1")))
        // The keys go into the database of the target.
        ok(Backups.restore(restore.copy(path = mapOf(dev.restudio.data.redis.RedisSession.DB to "2")), redis, null, monitor))
        assertEquals("x", text((redis as dev.restudio.data.redis.RedisSession).database(2).command(listOf("GET", "a:1"))))
      }
    }
  }

  fun `test MongoDB built-in round trip`() {
    if (!DockerSupport.enabled) return
    val port = DockerSupport.freePort()
    DockerSupport.cleanup(listOf(MONGO)) {
      DockerSupport.docker("run", "-d", "--name", MONGO, "-p", "127.0.0.1:$port:27017", "-e", "MONGO_INITDB_ROOT_USERNAME=root",
                           "-e", "MONGO_INITDB_ROOT_PASSWORD=secret", "mongo:8")
      val config = ConnectionConfig().apply { kind = DataKind.MONGODB; this.port = port; user = "root" }
      connect(config, "secret", port).use { session ->
        val client = (session as MongoSession).client
        val orders = client.getDatabase("shop").getCollection("orders")
        orders.insertMany(listOf(
          Document("customer", "ada").append("count", 3).append("big", 5_000_000_000L).append("price", Decimal128.parse("9.99"))
            .append("at", java.util.Date(1_700_000_000_000)).append("items", listOf(1, 2)).append("raw", byteArrayOf(1, 2, 3)),
          Document("customer", "bob").append("count", 1).append("address", Document("city", "Paris")),
        ))
        orders.createIndex(Document("customer", 1))
        client.getDatabase("shop").getCollection("empty").insertOne(Document("x", 1))
        client.getDatabase("shop").getCollection("empty").deleteMany(Document())
        val file = folder.resolve("shop.zip")
        val shop = mapOf(MongoSession.DATABASE to "shop")
        val backup = ok(Backups.backup(BackupRequest(config, shop, emptyList(), file, BackupMethod.AUTO), session, "secret", monitor))
        assertEquals(2L, backup.rows)
        assertEquals(BackupFileKind.MONGO_ZIP, BackupFiles.detect(file).kind)

        val restore = RestoreRequest(config, mapOf(MongoSession.DATABASE to "restored"), file, clean = true)
        ok(Backups.restore(restore, session, "secret", monitor))
        val copy = client.getDatabase("restored").getCollection("orders")
        assertEquals(2L, copy.countDocuments())
        val ada = copy.find(Document("customer", "ada")).first()!!
        assertEquals(3, ada.get("count"))
        assertEquals(5_000_000_000L, ada.get("big"))
        assertEquals(Decimal128.parse("9.99"), ada.get("price"))
        assertEquals(java.util.Date(1_700_000_000_000), ada.get("at"))
        assertEquals(orders.find(Document("customer", "ada")).first()!!.getObjectId("_id"), ada.getObjectId("_id"))
        assertTrue(copy.listIndexes().map { it.getString("name") }.toList().contains("customer_1"))
        assertTrue(client.getDatabase("restored").listCollectionNames().toList().contains("empty"))
        // Without "clean" the same ids collide.
        assertFalse(Backups.restore(restore.copy(clean = false), session, "secret", monitor).ok)
        ok(Backups.restore(restore, session, "secret", monitor))
        assertEquals(2L, copy.countDocuments())
        // Without a target database, the restore goes into the database of the file.
        client.getDatabase("shop").drop()
        ok(Backups.restore(restore.copy(path = emptyMap()), session, "secret", monitor))
        assertEquals(2L, orders.countDocuments())
        // One collection only.
        val single = folder.resolve("orders.zip")
        assertEquals(2L, ok(Backups.backup(BackupRequest(config, shop, listOf("orders"), single, BackupMethod.BUILT_IN), session, "secret", monitor)).rows)
      }
    }
  }

  private fun ok(result: BackupResult): BackupResult {
    assertTrue(result.log.joinToString("\n"), result.ok && !result.cancelled)
    return result
  }

  private fun count(session: DataSession, sql: String): String? =
    (session.execute(sql) as dev.restudio.data.api.QueryResult.Table).rows.single().single()

  private fun connect(config: ConnectionConfig, password: String?, port: Int): DataSession {
    DockerSupport.waitForPort(port)
    return DockerSupport.retry { config.kind.adapter().connect(config, password).also { it.children(null) } }
  }

  companion object {
    private const val POSTGRES = "restudio-backup-test-pg"
    private const val MYSQL = "restudio-backup-test-mysql"
    private const val REDIS = "restudio-backup-test-redis"
    private const val MONGO = "restudio-backup-test-mongo"
  }
}
