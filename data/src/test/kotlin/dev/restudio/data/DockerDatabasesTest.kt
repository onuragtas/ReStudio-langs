package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.schema.SchemaObjects
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.RowEdit
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnector
import dev.restudio.data.model.DataKind
import dev.restudio.data.redis.RedisKeyCommands
import dev.restudio.data.redis.RedisKeyType
import dev.restudio.data.redis.RedisSession
import java.nio.file.Files
import java.net.Socket
import dev.restudio.data.ui.SourceTab

/**
 * The SQL adapter against real PostgreSQL and MySQL servers in Docker.
 *
 * It runs only with `-Prestudio.data.docker=true`. It starts the containers itself and removes them at the end.
 */
class DockerDatabasesTest : BasePlatformTestCase() {
  private val enabled = System.getProperty("restudio.data.docker") == "true"

  fun `test PostgreSQL`() {
    if (!enabled) return
    withContainer("postgres:17", 5432, "-e", "POSTGRES_PASSWORD=secret", "-e", "POSTGRES_DB=shop") { port ->
      val config = ConnectionConfig().apply { kind = DataKind.POSTGRESQL; this.port = port; database = "shop"; user = "postgres" }
      // A native URL with the user and the password, as in DATABASE_URL.
      val native = ConnectionConfig().apply { kind = DataKind.POSTGRESQL; url = "postgresql://postgres:secret@127.0.0.1:$port/shop" }
      connect(native, "").use { session ->
        assertEquals("shop", (session.execute("SELECT current_database()") as QueryResult.Table).rows.single().single())
        // The server stops a slow statement after the statement timeout.
        session.setStatementTimeout(1)
        val slow = runCatching { session.execute("SELECT pg_sleep(5)") }.exceptionOrNull()
        assertTrue(slow.toString(), slow?.message.orEmpty().contains("cancel", ignoreCase = true))
        session.setStatementTimeout(0)
        // The driver gives these as "PARTITIONED TABLE", "MATERIALIZED VIEW", "SYSTEM TABLE" and "SYSTEM VIEW".
        session.execute("CREATE TABLE events (id int, at date) PARTITION BY RANGE (at)")
        session.execute("CREATE MATERIALIZED VIEW totals AS SELECT 1 AS x")
        fun names(schema: String, folder: Int) =
          session.children(session.children(session.children(null).first { it.name == schema })[folder]).map { it.name }
        assertTrue(names("public", 0).contains("events"))
        assertTrue(names("public", 1).contains("totals"))
        assertTrue(names("pg_catalog", 0).contains("pg_class"))
        assertTrue(names("information_schema", 1).contains("tables"))
        session.execute("DROP MATERIALIZED VIEW totals")
        session.execute("DROP TABLE events")
      }
      connect(config, "secret").use { session ->
        session.execute("CREATE SCHEMA sales")
        session.execute("CREATE TABLE sales.orders (id serial PRIMARY KEY, customer varchar(40) NOT NULL, data jsonb)")
        session.execute("INSERT INTO sales.orders (customer, data) VALUES ('ada', '{\"a\": 1}'), ('bob', NULL)")
        TreeWalk.check(session, mustHaveRows = setOf("pg_catalog/tables", "information_schema/views"))
        IndexScenario.check(session, mapOf("orders" to NodeKind.TABLE, "sales" to NodeKind.SCHEMA, "pg_class" to NodeKind.TABLE))
        SqlScenario.check(session, SqlScenario.Dialect(SqlScenario.ANSI, "TEXT", "NUMERIC(10,2)", "DATE", tablesFolder = listOf("public", "tables")))
        GridScenario.check(session, listOf("public", "tables"))
        TypesScenario.check(session, TypesScenario.POSTGRESQL, "timestamp")
        TypesScenario.checkLimits(session, TypesScenario.POSTGRESQL_LIMITS)
        val json = session.execute("SELECT data #> '{a}' AS a FROM sales.orders ORDER BY id") as QueryResult.Table
        assertEquals(listOf(listOf("1"), listOf(null)), json.rows)
        ConsoleScenario.check(session, "SELECT pg_sleep(30)")
        // The check changes the rows, so it comes last.
        check(session, schemaOrDatabase = "sales", schemaKind = NodeKind.SCHEMA, preview = "SELECT * FROM \"sales\".\"orders\" LIMIT 100;")
      }
    }
  }

  fun `test MySQL`() {
    if (!enabled) return
    withContainer("mysql:8.4", 3306, "-e", "MYSQL_ROOT_PASSWORD=secret", "-e", "MYSQL_DATABASE=sales") { port ->
      val config = ConnectionConfig().apply { kind = DataKind.MYSQL; this.port = port; database = "sales"; user = "root" }
      connect(config, "secret").use { session ->
        session.execute("CREATE TABLE orders (id int AUTO_INCREMENT PRIMARY KEY, customer varchar(40) NOT NULL, data json)")
        session.execute("INSERT INTO orders (customer, data) VALUES ('ada', '{\"a\": 1}'), ('bob', NULL)")
        TreeWalk.check(session, mustHaveRows = setOf("information_schema/views"))
        IndexScenario.check(session, mapOf("orders" to NodeKind.TABLE, "sales" to NodeKind.DATABASE))
        SqlScenario.check(session, SqlScenario.Dialect(SqlScenario.BACKTICK, "TEXT", "DECIMAL(10,2)", "DATE", tablesFolder = listOf("sales", "tables")))
        GridScenario.check(session, listOf("sales", "tables"))
        TypesScenario.check(session, TypesScenario.MYSQL, "DATETIME")
        TypesScenario.checkLimits(session, TypesScenario.MYSQL_LIMITS)
        ConsoleScenario.check(session, "SELECT SLEEP(30)")
        check(session, schemaOrDatabase = "sales", schemaKind = NodeKind.DATABASE, preview = "SELECT * FROM `sales`.`orders` LIMIT 100;")
      }
    }
  }

  fun `test Redis`() {
    if (!enabled) return
    withContainer("redis:8", 6379) { port ->
      val config = ConnectionConfig().apply { kind = DataKind.REDIS; this.port = port }
      connect(config, "").use { session ->
        session.execute("SET user:1:name \"Ada Lovelace\"")
        session.execute("HSET user:1:profile city London lang en")
        session.execute("RPUSH queue:jobs a b c")
        session.execute("ZADD board 10 ada 20 bob")
        session.execute("SET plain 1 EX 500")
        TreeWalk.check(session)
        IndexScenario.check(session, mapOf("user:1:profile" to NodeKind.KEY, "queue:" to NodeKind.FOLDER, "user:1:" to NodeKind.FOLDER, "board" to NodeKind.KEY))
        val top = session.children(null)
        assertEquals(listOf("queue", "user", "board", "plain"), top.map { it.name })
        assertEquals("2 keys", top[1].detail)
        // The key pattern of the tree filter goes to SCAN MATCH. A group keeps only the matching keys below it.
        assertEquals(listOf("queue", "board"), session.children(null, "[qb]*").map { it.name })
        val profileTop = session.children(null, "*:profile")
        assertEquals(listOf("user" to "1 key"), profileTop.map { it.name to it.detail })
        val profileIds = session.children(profileTop.single(), "*:profile")
        assertEquals(listOf("profile"), session.children(profileIds.single(), "*:profile").map { it.name })
        assertTrue(session.children(null, "nothing:*").isEmpty())
        assertTrue(top[3].detail, top[3].detail!!.matches(Regex("string, TTL \\d+ s")))
        val userIds = session.children(top[1])
        assertEquals(listOf("1"), userIds.map { it.name })
        val keys = session.children(userIds.single())
        assertEquals(listOf("name" to "string", "profile" to "hash"), keys.map { it.name to it.detail })
        assertEquals("HGETALL user:1:profile", session.previewQuery(keys[1]))
        val hash = session.execute("HGETALL user:1:profile") as QueryResult.Table
        assertEquals(listOf("field", "value"), hash.columns)
        assertEquals(listOf(listOf("city", "London"), listOf("lang", "en")), hash.rows)
        val name = session.execute("GET user:1:name") as QueryResult.Table
        assertEquals(listOf(listOf("Ada Lovelace")), name.rows)
        val board = session.execute(session.previewQuery(top[2])!!) as QueryResult.Table
        assertEquals(listOf(listOf("ada", "10"), listOf("bob", "20")), board.rows)
        val list = session.execute("LRANGE queue:jobs 0 -1") as QueryResult.Table
        assertEquals(listOf("a", "b", "c"), list.rows.map { it[1] })
        assertEquals("(nil)", (session.execute("GET missing") as QueryResult.Message).text)

        // The values change through the result table.
        session.applyEdits(name.editTarget!!, listOf(RowEdit.Update(emptyMap(), mapOf("value" to "Grace"))))
        session.applyEdits((session.execute("GET plain") as QueryResult.Table).editTarget!!, listOf(RowEdit.Update(emptyMap(), mapOf("value" to "2"))))
        assertTrue((session.execute("TTL plain") as QueryResult.Message).text.toLong() > 0)
        session.applyEdits(hash.editTarget!!, listOf(RowEdit.Update(mapOf("field" to "city"), mapOf("value" to "Paris")), RowEdit.Delete(mapOf("field" to "lang"))))
        val ranged = session.execute("LRANGE queue:jobs 1 -1") as QueryResult.Table
        session.applyEdits(ranged.editTarget!!, listOf(RowEdit.Update(mapOf("#" to "2"), mapOf("value" to "C")), RowEdit.Delete(mapOf("#" to "1"))))
        session.applyEdits(board.editTarget!!, listOf(RowEdit.Update(mapOf("member" to "ada"), mapOf("score" to "30")), RowEdit.Delete(mapOf("member" to "bob"))))
        assertEquals(listOf(listOf("Grace")), (session.execute("GET user:1:name") as QueryResult.Table).rows)
        assertEquals(listOf(listOf("city", "Paris")), (session.execute("HGETALL user:1:profile") as QueryResult.Table).rows)
        assertEquals(listOf("a", "C"), (session.execute("LRANGE queue:jobs 0 -1") as QueryResult.Table).rows.map { it[1] })
        assertEquals(listOf(listOf("ada", "30")), (session.execute("ZRANGE board 0 -1 WITHSCORES") as QueryResult.Table).rows)
        assertNull((session.execute("LRANGE queue:jobs -2 -1") as QueryResult.Table).editTarget)
        val error = runCatching { session.execute("NOSUCHCOMMAND") }.exceptionOrNull()
        assertTrue(error?.message, error?.message?.contains("unknown command") == true)

        // The key actions of the tree.
        fun run(commands: List<String>) = commands.map(session::execute)
        fun message(command: String) = (session.execute(command) as QueryResult.Message).text
        val values = mapOf(
          RedisKeyType.STRING to "Ğüşİçö 漢字 \"quoted\"\nsecond line", RedisKeyType.HASH to "name=Ada\ncity=İzmir",
          RedisKeyType.LIST to "a\nb c", RedisKeyType.SET to "go\nphp", RedisKeyType.ZSET to "ada=1.5\nbob=2", RedisKeyType.STREAM to "level=info",
        )
        for ((type, value) in values) run(RedisKeyCommands.create("new:${type.id}", type, value, 100))
        for (type in values.keys) {
          assertEquals(type.id, message("TYPE new:${type.id}"))
          assertTrue(message("TTL new:${type.id}").toLong() in 1..100)
        }
        assertEquals(listOf(listOf(values.getValue(RedisKeyType.STRING))), (session.execute("GET new:string") as QueryResult.Table).rows)
        assertEquals(listOf(listOf("name", "Ada"), listOf("city", "İzmir")), (session.execute("HGETALL new:hash") as QueryResult.Table).rows)
        assertEquals(listOf("a", "b c"), (session.execute("LRANGE new:list 0 -1") as QueryResult.Table).rows.map { it[1] })
        assertEquals("1", message(RedisKeyCommands.rename("new:list", "new:renamed list")))
        assertEquals("0", message(RedisKeyCommands.rename("new:set", "new:hash")))
        assertEquals("1", message(RedisKeyCommands.ttl("new:hash", null)))
        assertEquals("-1", message("TTL new:hash"))
        val group = session.children(session.children(null).single { it.name == "new" })
        assertEquals(listOf("hash", "renamed list", "set", "stream", "string", "zset"), group.map { it.name })
        group.forEach { session.execute(RedisKeyCommands.delete(it.path.getValue(RedisSession.KEY))) }
        assertTrue(session.children(null).none { it.name == "new" })
        checkKeyEditor(session)
      }
    }
  }

  fun `test MongoDB`() {
    if (!enabled) return
    withContainer("mongo:8", 27017, "-e", "MONGO_INITDB_ROOT_USERNAME=root", "-e", "MONGO_INITDB_ROOT_PASSWORD=secret") { port ->
      val config = ConnectionConfig().apply { kind = DataKind.MONGODB; this.port = port; user = "root" }
      connect(config, "secret").use { session ->
        // The automatic driver choice keeps the modern driver for a new server.
        assertTrue(session is dev.restudio.data.mongo.MongoSession)
        session.execute("use shop")
        session.execute("db.orders.insertMany([{customer: 'ada', total: 120, items: [1, 2]}, {customer: 'bob', total: 30, address: {city: 'Paris'}}])")
        session.execute("db.orders.createIndex({customer: 1})")
        TreeWalk.check(session)
        IndexScenario.check(session, mapOf("orders" to NodeKind.COLLECTION, "shop" to NodeKind.DATABASE))
        val databases = session.children(null)
        val shop = databases.single { it.name == "shop" }
        assertEquals("shop", databases.first().name)
        val orders = session.children(shop).single()
        assertEquals("orders", orders.name)
        assertEquals(listOf("_id_", "customer_1"), session.children(orders).map { it.name })
        assertEquals("db.orders.find({}).limit(100)", session.previewQuery(orders))
        val all = session.execute(session.previewQuery(orders)!!) as QueryResult.Table
        assertEquals(listOf("_id", "customer", "total", "items", "address"), all.columns)
        assertEquals(listOf("ada", "120", "[1, 2]", null), all.rows[0].drop(1))
        assertEquals("{\"city\": \"Paris\"}", all.rows[1][4])
        val big = session.execute("db.orders.find({total: {\$gt: 100}}, {_id: 0, customer: 1})") as QueryResult.Table
        assertEquals(listOf(listOf("ada")), big.rows)
        val grouped = session.execute("db.orders.aggregate([{\$group: {_id: null, sum: {\$sum: '\$total'}}}])") as QueryResult.Table
        assertEquals("150", grouped.rows.single()[1])
        assertEquals("2", (session.execute("db.orders.countDocuments({})") as QueryResult.Message).text)
        assertEquals("1 documents matched, 1 changed", (session.execute("db.orders.updateOne({customer: 'bob'}, {\$set: {total: 35}})") as QueryResult.Message).text)
        assertEquals("1 documents deleted", (session.execute("db.orders.deleteOne({customer: 'bob'})") as QueryResult.Message).text)
        val model = session.completionModel()
        assertEquals(listOf("_id", "customer", "total", "items"), model.tables.single { it.name == "orders" }.columns)
        val found = session.execute("db.orders.find({})") as QueryResult.Table
        val target = found.editTarget!!
        assertEquals(setOf("customer", "total", "items"), target.editableColumns)
        session.applyEdits(target, listOf(RowEdit.Update(mapOf("_id" to found.rows[0][0]), mapOf("total" to "99", "customer" to "Ada L."))))
        val changed = session.execute("db.orders.findOne({total: 99})") as QueryResult.Table
        assertEquals("Ada L.", changed.rows.single()[1])
        assertNull((session.execute("db.orders.aggregate([])") as QueryResult.Table).editTarget)
        // The server stops a slow read after the statement timeout (maxTimeMS).
        session.execute("db.slow.insertMany([" + (1..20).joinToString(", ") { "{n: $it}" } + "])")
        session.setStatementTimeout(1)
        val slow = runCatching { session.execute("db.slow.find({\$where: 'sleep(200) || true'})") }.exceptionOrNull()
        assertTrue(slow.toString(), slow?.message.orEmpty().contains("time limit", ignoreCase = true) || slow?.message.orEmpty().contains("MaxTimeMS", ignoreCase = true))
        session.setStatementTimeout(0)
        assertEquals(20, (session.execute("db.slow.find({\$where: 'sleep(1) || true'})") as QueryResult.Table).rows.size)
        checkMongoEditor(session)
        val people = DataNode(NodeKind.COLLECTION, "people", mapOf("database" to "shop", "collection" to "people"))
        checkSourceEditorUi(project, testRootDisposable, config, "secret", listOf(SourceTab.MONGO_COLLECTION to people, SourceTab.MONGO_SERVER to null))
      }
    }
  }

  /** PostgreSQL is only on a Docker network. Only the SSH server can reach it, so each connection must use the tunnel. */
  fun `test SSH tunnel`() {
    if (!enabled) return
    val network = "restudio-data-ssh"
    val database = "restudio-data-ssh-pg"
    val server = "restudio-data-ssh-server"
    val keyDir = Files.createTempDirectory("restudio-ssh")
    val keyFile = keyDir.resolve("id_ed25519")
    run("ssh-keygen", "-q", "-t", "ed25519", "-N", "keypass", "-C", "restudio-test", "-f", keyFile.toString())
    val publicKey = Files.readString(keyDir.resolve("id_ed25519.pub")).trim()
    val sshPort = java.net.ServerSocket(0).use { it.localPort }
    // Each run makes a new SSH server with a new host key.
    Files.deleteIfExists(dev.restudio.data.ssh.SshTunnel.knownHostsFile())
    fun startServer() {
      docker("rm", "-f", server, check = false)
      docker("run", "-d", "--name", server, "--network", network, "-p", "127.0.0.1:$sshPort:22", "-e", "PUBKEY=$publicKey", "alpine:3",
             "sh", "-c", "apk add --no-cache openssh >/dev/null && ssh-keygen -A && echo root:sshpass | chpasswd && " +
                         "mkdir -p /root/.ssh && echo \"\$PUBKEY\" > /root/.ssh/authorized_keys && chmod 600 /root/.ssh/authorized_keys && " +
                         "exec /usr/sbin/sshd -D -e -o PermitRootLogin=yes -o PasswordAuthentication=yes -o AllowTcpForwarding=yes")
    }
    try {
      docker("rm", "-f", server, database, check = false)
      docker("network", "rm", network, check = false)
      docker("network", "create", network)
      docker("run", "-d", "--name", database, "--network", network, "-e", "POSTGRES_PASSWORD=secret", "postgres:17")
      startServer()
      val config = ConnectionConfig().apply {
        kind = DataKind.POSTGRESQL; host = database; port = 5432; user = "postgres"
        sshEnabled = true; sshHost = "127.0.0.1"; this.sshPort = sshPort; sshUser = "root"
      }
      // Password authentication. The retry waits for sshd and PostgreSQL.
      retry { DataConnector.connect(config, "secret", "sshpass") }.use { session ->
        assertEquals("1", (session.execute("SELECT 1 AS one") as QueryResult.Table).rows.single().single())
      }
      // Key authentication with a passphrase.
      val withKey = config.copy().also { it.sshKeyFile = keyFile.toString() }
      DataConnector.connect(withKey, "secret", "keypass").use { session ->
        assertEquals("postgres", (session.execute("SELECT current_user") as QueryResult.Table).rows.single().single())
      }
      val wrong = runCatching { DataConnector.connect(config, "secret", "wrong").close() }.exceptionOrNull()
      assertTrue(wrong?.message, wrong?.message?.contains("Auth fail", ignoreCase = true) == true)

      // A new server on the same address has another host key. The stored key stops the connection.
      startServer()
      val changed = runCatching { retry(untilMessage = "changed") { DataConnector.connect(config, "secret", "sshpass") }.close() }.exceptionOrNull()
      assertTrue(changed?.message, changed?.message?.contains("HostKey has been changed") == true)
    }
    finally {
      docker("rm", "-f", server, database, check = false)
      docker("network", "rm", network, check = false)
      keyDir.toFile().deleteRecursively()
    }
  }

  /** Repeats [block] for up to two minutes. With [untilMessage], an error with that text ends the repeats at once. */
  private fun <T> retry(untilMessage: String? = null, block: () -> T): T {
    val end = System.currentTimeMillis() + 120_000
    while (true) {
      try {
        return block()
      }
      catch (e: Exception) {
        if (untilMessage != null && e.message?.contains(untilMessage) == true) throw e
        if (System.currentTimeMillis() > end) throw e
        Thread.sleep(1000)
      }
    }
  }

  private fun run(vararg command: String) {
    val process = ProcessBuilder(*command).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    check(process.waitFor() == 0) { "${command.joinToString(" ")} failed: $output" }
  }

  private fun check(session: DataSession, schemaOrDatabase: String, schemaKind: NodeKind, preview: String) {
    val top = session.children(null)
    val schema = top.single { it.name == schemaOrDatabase }
    assertEquals(schemaKind, schema.kind)
    val tables = session.children(session.children(schema).single { it.name == "tables" })
    val orders = tables.single { it.name == "orders" }
    val columns = SchemaObjects.columns(session, orders)
    assertEquals(listOf("id", "customer", "data"), columns.map { it.name })
    assertEquals(NodeKind.KEY, columns[0].kind)
    assertEquals("varchar(40) not null", columns[1].detail)
    assertEquals(preview, session.previewQuery(orders))
    val rows = session.execute(preview) as QueryResult.Table
    assertEquals(listOf("ada", "bob"), rows.rows.map { it[1] })
    val model = session.completionModel()
    val modelOrders = model.tables.single { it.name == "orders" }
    assertEquals(listOf("id", "customer", "data"), modelOrders.columns)
    assertTrue(model.tables.none { it.schema == "information_schema" || it.schema?.startsWith("pg_") == true })

    // The preview result can change: the key is the integer id, the new value goes as text.
    val target = rows.editTarget!!
    assertEquals(listOf("id"), target.keyColumns)
    assertEquals(setOf("customer", "data"), target.editableColumns)
    val id = rows.rows[0][0]
    assertEquals(2, session.applyEdits(target, listOf(
      RowEdit.Update(mapOf("id" to id), mapOf("customer" to "grace", "data" to null)),
      RowEdit.Delete(mapOf("id" to rows.rows[1][0])),
    )))
    val after = session.execute(preview) as QueryResult.Table
    assertEquals(listOf(listOf(id, "grace", null)), after.rows)
    // A failed edit changes nothing.
    val failed = runCatching {
      session.applyEdits(target, listOf(RowEdit.Update(mapOf("id" to id), mapOf("customer" to "x")), RowEdit.Delete(mapOf("id" to "999"))))
    }
    assertTrue(failed.isFailure)
    assertEquals(after.rows, (session.execute(preview) as QueryResult.Table).rows)
  }

  /** Connects again until the server accepts the connection. A database server opens its port before it is ready. */
  private fun connect(config: ConnectionConfig, password: String): DataSession {
    val end = System.currentTimeMillis() + 120_000
    while (true) {
      try {
        return config.kind.adapter().connect(config, password)
      }
      catch (e: Exception) {
        if (System.currentTimeMillis() > end) throw e
        Thread.sleep(1000)
      }
    }
  }

  private fun withContainer(image: String, port: Int, vararg env: String, block: (Int) -> Unit) {
    // A free port, so that the test does not collide with other containers on the machine.
    val hostPort = java.net.ServerSocket(0).use { it.localPort }
    val name = "restudio-data-test-$port"
    docker("rm", "-f", name, check = false)
    docker("run", "-d", "--name", name, "-p", "127.0.0.1:$hostPort:$port", *env, image)
    try {
      val end = System.currentTimeMillis() + 60_000
      while (runCatching { Socket("127.0.0.1", hostPort).close() }.isFailure) {
        check(System.currentTimeMillis() < end) { "The port $hostPort did not open" }
        Thread.sleep(500)
      }
      block(hostPort)
    }
    finally {
      docker("rm", "-f", name, check = false)
    }
  }

  private fun docker(vararg args: String, check: Boolean = true) {
    val process = ProcessBuilder("docker", *args).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    val code = process.waitFor()
    if (check && code != 0) error("docker ${args.joinToString(" ")} failed: $output")
  }
}
