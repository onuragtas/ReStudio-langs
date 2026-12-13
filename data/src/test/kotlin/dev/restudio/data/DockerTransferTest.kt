package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.QueryResult
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import dev.restudio.data.mongo.MongoSession
import dev.restudio.data.redis.RedisSession
import dev.restudio.data.schema.SchemaReader
import dev.restudio.data.schema.jdbc
import dev.restudio.data.transfer.LoadMode
import dev.restudio.data.transfer.SavedTransfer
import dev.restudio.data.transfer.TransferActions
import dev.restudio.data.transfer.TransferSpec
import dev.restudio.data.transfer.TransferSummary
import dev.restudio.data.transfer.TransferTasks
import dev.restudio.data.transfer.Transfers
import org.bson.Document
import java.nio.file.Files

/**
 * The transfers between real servers in Docker: MySQL to PostgreSQL, PostgreSQL to SQLite, Redis to Redis and MongoDB
 * to MongoDB and SQL. It runs only with `-Prestudio.data.docker=true`. It starts its own containers and removes them.
 */
class DockerTransferTest : BasePlatformTestCase() {
  fun `test MySQL to PostgreSQL to SQLite and a saved task`() {
    if (!DockerSupport.enabled) return
    val mysqlPort = DockerSupport.freePort()
    val pgPort = DockerSupport.freePort()
    DockerSupport.cleanup(listOf(MYSQL, POSTGRES)) {
      DockerSupport.docker("run", "-d", "--name", MYSQL, "-p", "127.0.0.1:$mysqlPort:3306", "-e", "MYSQL_ROOT_PASSWORD=secret", "-e", "MYSQL_DATABASE=shop", "mysql:8.4")
      DockerSupport.docker("run", "-d", "--name", POSTGRES, "-p", "127.0.0.1:$pgPort:5432", "-e", "POSTGRES_PASSWORD=secret", "-e", "POSTGRES_DB=shop", "postgres:17")
      val mysqlConfig = ConnectionConfig().apply { kind = DataKind.MYSQL; port = mysqlPort; database = "shop"; user = "root" }
      val pgConfig = ConnectionConfig().apply { kind = DataKind.POSTGRESQL; port = pgPort; database = "shop"; user = "postgres" }
      connect(mysqlConfig, "secret", mysqlPort).use { mysql ->
        connect(pgConfig, "secret", pgPort).use { pg ->
          TransferScenario.fillShop(mysql, JdbcDialect.MYSQL)
          mysql.execute("CREATE TABLE extras (id int PRIMARY KEY, data json, kind enum('a','b'), big bigint unsigned, flag bit(1), at datetime(6))")
          mysql.execute("INSERT INTO extras VALUES (1, '{\"a\": 5}', 'b', 18446744073709551615, b'1', '2026-05-06 07:08:09.123456')")
          val spec = TransferSpec("mysql", "pg", mapOf(JdbcSession.CATALOG to "shop"), mapOf(JdbcSession.SCHEMA to "public"), batchSize = 2)
          ok(Transfers.run(spec, mysql, pg, pgConfig))
          TransferScenario.checkShop(pg)
          val orders = SchemaReader(pg.jdbc()!!).table(mapOf(JdbcSession.SCHEMA to "public", JdbcSession.TABLE to "orders"))
          assertEquals(listOf("customers"), orders.foreignKeys.map { it.refTable })
          assertEquals(listOf("orders_by_customer"), orders.indexes.map { it.name })
          assertEquals(listOf("5", "b", "18446744073709551615", "true", "2026-05-06 07:08:09.123456"),
                       row(pg, "SELECT data->>'a', kind, big::text, flag::text, at::text FROM extras"))
          assertEquals("jsonb", row(pg, "SELECT data_type FROM information_schema.columns WHERE table_name = 'extras' AND column_name = 'data'").single())
          // The identity of the copied table goes on after the copied keys.
          pg.execute("INSERT INTO customers (name) VALUES ('new')")
          assertEquals("4", row(pg, "SELECT id FROM customers WHERE name = 'new'").single())

          mysql.execute("UPDATE customers SET name = 'Ada L.' WHERE id = 1")
          ok(Transfers.run(spec.copy(objects = listOf("customers"), mode = LoadMode.UPSERT), mysql, pg, pgConfig))
          assertEquals(listOf("4", "Ada L."), row(pg, "SELECT COUNT(*), MAX(CASE WHEN id = 1 THEN name END) FROM customers"))
          pg.execute("DELETE FROM customers WHERE id = 4")
          pg.execute("UPDATE customers SET name = 'Ada' WHERE id = 1")

          val file = Files.createTempFile("restudio-transfer", ".db")
          val liteConfig = ConnectionConfig().apply { kind = DataKind.SQLITE; this.file = file.toString() }
          liteConfig.kind.adapter().connect(liteConfig, null).use { lite ->
            val toLite = TransferSpec("pg", "lite", mapOf(JdbcSession.SCHEMA to "public"), emptyMap(), listOf("customers", "orders"))
            ok(Transfers.run(toLite, pg, lite, liteConfig))
            TransferScenario.checkShop(lite)
            // A saved task runs again after a restart: it goes through its JSON text.
            val saved = TransferTasks.decode(TransferTasks.encode(SavedTransfer("nightly", toLite.copy(mode = LoadMode.TRUNCATE))))!!
            pg.execute("INSERT INTO orders (id, customer, total) VALUES (14, 2, 1)")
            ok(Transfers.run(saved.spec, pg, lite, liteConfig))
            assertEquals("5", row(lite, "SELECT COUNT(*) FROM orders").single())
            ok(Transfers.run(saved.spec, pg, lite, liteConfig))
            assertEquals("5", row(lite, "SELECT COUNT(*) FROM orders").single())
          }
        }
      }
    }
  }

  fun `test Redis to Redis with TTL`() {
    if (!DockerSupport.enabled) return
    val sourcePort = DockerSupport.freePort()
    val targetPort = DockerSupport.freePort()
    DockerSupport.cleanup(listOf(REDIS_SOURCE, REDIS_TARGET)) {
      DockerSupport.docker("run", "-d", "--name", REDIS_SOURCE, "-p", "127.0.0.1:$sourcePort:6379", "redis:8")
      DockerSupport.docker("run", "-d", "--name", REDIS_TARGET, "-p", "127.0.0.1:$targetPort:6379", "redis:8")
      val sourceConfig = ConnectionConfig().apply { kind = DataKind.REDIS; port = sourcePort }
      val targetConfig = ConnectionConfig().apply { kind = DataKind.REDIS; port = targetPort }
      connect(sourceConfig, null, sourcePort).use { source ->
        connect(targetConfig, null, targetPort).use { target ->
          fun cmd(session: DataSession, vararg args: String) = session.command(args.toList())
          fun text(value: Any?) = (value as? ByteArray)?.let { String(it) } ?: value
          cmd(source, "SET", "a:1", "x", "EX", "1000")
          cmd(source, "HSET", "a:h", "f", "v")
          cmd(source, "RPUSH", "a:l", "1", "2")
          cmd(source, "SET", "b:1", "y")
          val spec = TransferSpec("s", "t", pattern = "a:*")
          assertEquals(3L, ok(Transfers.run(spec, source, target, targetConfig)).rows)
          val ttl = cmd(target, "PTTL", "a:1") as Long
          assertTrue("$ttl", ttl in 1..1_000_000)
          assertEquals("v", text(cmd(target, "HGET", "a:h", "f")))
          assertEquals(2L, cmd(target, "LLEN", "a:l"))
          assertEquals(-1L, cmd(target, "PTTL", "a:h"))
          assertNull(cmd(target, "GET", "b:1"))
          // Without REPLACE the keys that exist stay; with it they change.
          cmd(source, "SET", "a:1", "changed")
          val skipped = ok(Transfers.run(spec, source, target, targetConfig))
          assertEquals(3L, skipped.items.single().skipped)
          assertEquals("x", text(cmd(target, "GET", "a:1")))
          assertEquals(3L, ok(Transfers.run(spec.copy(replace = true), source, target, targetConfig)).rows)
          assertEquals("changed", text(cmd(target, "GET", "a:1")))
          // A move to another database of the same server, and a copy with a new name.
          val move = TransferSpec("s", "s", targetPath = mapOf(RedisSession.DB to "3"), objects = listOf("b:1"), move = true)
          connect(sourceConfig, null, sourcePort).use { again -> ok(Transfers.run(move, source, again, sourceConfig, sourceConfig = sourceConfig)) }
          assertNull(cmd(source, "GET", "b:1"))
          assertEquals("y", text((source as RedisSession).database(3).command(listOf("GET", "b:1"))))
          ok(Transfers.run(TransferSpec("s", "s", objects = listOf("a:l"), newName = "a:copy"), source, source, sourceConfig))
          assertEquals(2L, cmd(source, "LLEN", "a:copy"))
        }
      }
    }
  }

  fun `test MongoDB to MongoDB and SQL`() {
    if (!DockerSupport.enabled) return
    val port = DockerSupport.freePort()
    DockerSupport.cleanup(listOf(MONGO)) {
      DockerSupport.docker("run", "-d", "--name", MONGO, "-p", "127.0.0.1:$port:27017", "-e", "MONGO_INITDB_ROOT_USERNAME=root",
                           "-e", "MONGO_INITDB_ROOT_PASSWORD=secret", "mongo:8")
      val config = ConnectionConfig().apply { kind = DataKind.MONGODB; this.port = port; user = "root" }
      connect(config, "secret", port).use { source ->
        connect(config, "secret", port).use { target ->
          val client = (source as MongoSession).client
          val orders = client.getDatabase("shop").getCollection("orders")
          orders.insertMany(listOf(
            Document("customer", "ada").append("total", 120).append("items", listOf(1, 2)).append("at", java.util.Date(1_700_000_000_000)),
            Document("customer", "bob").append("total", 30.5).append("address", Document("city", "Paris")),
          ))
          orders.createIndex(Document("customer", 1))
          val spec = TransferSpec("s", "t", mapOf(MongoSession.DATABASE to "shop"), mapOf(MongoSession.DATABASE to "backup"))
          ok(Transfers.run(spec, source, target, config))
          val copy = client.getDatabase("backup").getCollection("orders")
          assertEquals(2L, copy.countDocuments())
          assertEquals("Paris", copy.find(Document("customer", "bob")).first()!!.get("address", Document::class.java).getString("city"))
          assertTrue(copy.listIndexes().map { it.getString("name") }.toList().contains("customer_1"))
          ok(Transfers.run(spec.copy(mode = LoadMode.UPSERT), source, target, config))
          assertEquals(2L, copy.countDocuments())

          val file = Files.createTempFile("restudio-transfer", ".db")
          val liteConfig = ConnectionConfig().apply { kind = DataKind.SQLITE; this.file = file.toString() }
          liteConfig.kind.adapter().connect(liteConfig, null).use { lite ->
            ok(Transfers.run(TransferSpec("s", "lite", mapOf(MongoSession.DATABASE to "shop")), source, lite, liteConfig))
            val ada = row(lite, "SELECT customer, total, items, at, address FROM orders WHERE customer = 'ada'")
            assertEquals(listOf("ada", 120.0, "[1, 2]"), listOf(ada[0], ada[1]?.toDouble(), ada[2]))
            assertTrue(ada[3], ada[3]!!.startsWith("2023-11-1"))
            assertNull(ada[4])
            assertEquals("{\"city\": \"Paris\"}", row(lite, "SELECT address FROM orders WHERE customer = 'bob'").single())
            TransferScenario.fillShop(lite, JdbcDialect.SQLITE, "s_")
            ok(Transfers.run(TransferSpec("lite", "t", emptyMap(), mapOf(MongoSession.DATABASE to "fromsql"), listOf("s_customers")), lite, target, config))
            val customers = client.getDatabase("fromsql").getCollection("s_customers")
            assertEquals(3L, customers.countDocuments())
            val first = customers.find(Document("_id", 1)).first()!!
            assertEquals("Ada", first.getString("name"))
            assertEquals(true, first.getBoolean("vip"))
          }
        }
      }
    }
  }

  private fun ok(summary: TransferSummary): TransferSummary {
    assertTrue(TransferActions.summaryText(summary), summary.failed.isEmpty() && !summary.cancelled)
    return summary
  }

  private fun row(session: DataSession, sql: String): List<String?> = (session.execute(sql) as QueryResult.Table).rows.single()

  private fun connect(config: ConnectionConfig, password: String?, port: Int): DataSession {
    DockerSupport.waitForPort(port)
    return DockerSupport.retry { config.kind.adapter().connect(config, password).also { it.children(null) } }
  }

  companion object {
    private const val MYSQL = "restudio-transfer-test-mysql"
    private const val POSTGRES = "restudio-transfer-test-pg"
    private const val REDIS_SOURCE = "restudio-transfer-test-redis-a"
    private const val REDIS_TARGET = "restudio-transfer-test-redis-b"
    private const val MONGO = "restudio-transfer-test-mongo"
  }
}
