package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.backup.BackupContent
import dev.restudio.data.backup.BackupEntry
import dev.restudio.data.backup.BackupFileKind
import dev.restudio.data.backup.BackupFileNames
import dev.restudio.data.backup.BackupFiles
import dev.restudio.data.backup.BackupHistory
import dev.restudio.data.backup.BackupMethod
import dev.restudio.data.backup.BackupMonitor
import dev.restudio.data.backup.BackupRequest
import dev.restudio.data.backup.Backups
import dev.restudio.data.backup.NativeCommand
import dev.restudio.data.backup.NativeCommands
import dev.restudio.data.backup.NativeRunner
import dev.restudio.data.backup.NativeTool
import dev.restudio.data.backup.RedisBackup
import dev.restudio.data.backup.RestoreRequest
import dev.restudio.data.backup.SqlCleaner
import dev.restudio.data.backup.ToolEndpoint
import dev.restudio.data.backup.ToolLocator
import dev.restudio.data.backup.ToolVersion
import dev.restudio.data.backup.VersionCheck
import dev.restudio.data.backup.VersionChecks
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.TlsMode
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.GZIPOutputStream

/** The logic of the backups: the tool search, the versions, the command lines, the file kinds and the built-in formats. */
class BackupLogicTest : BasePlatformTestCase() {
  private val secret = "s3cr\"et pass"
  private val endpoint = ToolEndpoint("db.local", 5433, "ada", secret, "shop", TlsMode.REQUIRE)

  private fun tool(folder: Path, name: String): Path {
    Files.createDirectories(folder)
    val file = folder.resolve(name)
    Files.writeString(file, "#!/bin/sh\necho '$name (PostgreSQL) 17.2'\n")
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"))
    return file
  }

  fun `test the locator finds the newest install folder, then PATH, then the override`() {
    val root = Files.createTempDirectory("restudio-tools")
    tool(root.resolve("opt/homebrew/opt/postgresql@9/bin"), "pg_dump")
    val newest = tool(root.resolve("opt/homebrew/opt/postgresql@17/bin"), "pg_dump")
    assertEquals(newest, ToolLocator(null, root).find(NativeTool.PG_DUMP))
    assertNull(ToolLocator(null, root).find(NativeTool.MYSQLDUMP))
    val onPath = tool(root.resolve("custom/bin"), "pg_dump")
    assertEquals(onPath, ToolLocator(root.resolve("custom/bin").toString(), root).find(NativeTool.PG_DUMP))
    // The override can be the tool file: the other tools of its folder are found too.
    val own = tool(root.resolve("own"), "pg_dump")
    val restore = tool(root.resolve("own"), "pg_restore")
    assertEquals(own, ToolLocator(root.resolve("custom/bin").toString(), root).find(NativeTool.PG_DUMP, own.toString()))
    assertEquals(restore, ToolLocator(null, root).find(NativeTool.PG_RESTORE, own.toString()))
    // Postgres.app keeps its versions in one folder.
    val app = tool(root.resolve("Applications/Postgres.app/Contents/Versions/16/bin"), "psql")
    assertEquals(app, ToolLocator(null, root).find(NativeTool.PSQL))
  }

  fun `test the versions of the tools and the servers`() {
    assertEquals(ToolVersion(18, 6, "pg_dump (PostgreSQL) 18.6"), ToolVersion.parse("pg_dump (PostgreSQL) 18.6\n"))
    assertEquals(8, ToolVersion.parse("mysqldump  Ver 8.4.0 for macos14.2 on arm64 (Homebrew)")!!.major)
    val maria = ToolVersion.parse("mysqldump  Ver 10.19 Distrib 10.11.6-MariaDB, for debian-linux-gnu (aarch64)")!!
    assertEquals(listOf(10, 11, 1), listOf(maria.major, maria.minor, if (maria.mariaDb) 1 else 0))
    assertEquals(11, ToolVersion.parse("mysqldump from 11.4.2-MariaDB, client 10.19 for osx10.19 (arm64)")!!.major)
    assertEquals(100, ToolVersion.parse("mongodump version: 100.9.4\ngit version: abc")!!.major)
    assertNull(ToolVersion.parse(""))

    val pg16 = ToolVersion(16, 2, "16.2")
    val pg17 = ToolVersion(17, 1, "17.1")
    assertFalse(VersionChecks.check(NativeTool.PG_DUMP, pg16, pg17).usable)
    assertEquals(VersionCheck(true, null), VersionChecks.check(NativeTool.PG_DUMP, pg17, pg16))
    val flavor = VersionChecks.check(NativeTool.MYSQLDUMP, ToolVersion(8, 4, "mysqldump 8.4"), ToolVersion(11, 4, "11.4.2-MariaDB", mariaDb = true))
    assertTrue(flavor.usable)
    assertNotNull(flavor.message)
    assertEquals(VersionCheck(true, null), VersionChecks.check(NativeTool.MONGODUMP, ToolVersion(100, 9, ""), null))
  }

  fun `test the choice between the native tool and the built-in method`() {
    val tool = Path.of("/usr/bin/pg_dump")
    val old = VersionCheck(false, "old")
    assertEquals(Backups.Choice(tool, emptyList()), Backups.choose(BackupMethod.AUTO, NativeTool.PG_DUMP, null, tool, VersionCheck(true, null)))
    assertNull(Backups.choose(BackupMethod.AUTO, NativeTool.PG_DUMP, null, null, null).tool)
    assertEquals(1, Backups.choose(BackupMethod.AUTO, NativeTool.PG_DUMP, null, null, null).notes.size)
    assertNull(Backups.choose(BackupMethod.AUTO, NativeTool.PG_DUMP, null, tool, old).tool)
    assertNull(Backups.choose(BackupMethod.AUTO, NativeTool.PG_DUMP, "url", tool, null).tool)
    assertNull(Backups.choose(BackupMethod.AUTO, NativeTool.REDIS_CLI, null, tool, null, autoNative = false).tool)
    assertNull(Backups.choose(BackupMethod.BUILT_IN, NativeTool.PG_DUMP, null, tool, null).tool)
    assertEquals(tool, Backups.choose(BackupMethod.NATIVE, NativeTool.PG_DUMP, null, tool, null).tool)
    assertTrue(runCatching { Backups.choose(BackupMethod.NATIVE, NativeTool.PG_DUMP, null, null, null) }.isFailure)
    assertTrue(runCatching { Backups.choose(BackupMethod.NATIVE, NativeTool.PG_DUMP, null, tool, old) }.isFailure)
    assertTrue(runCatching { Backups.choose(BackupMethod.NATIVE, NativeTool.PG_DUMP, "url", tool, null) }.isFailure)

    fun problem(kind: DataKind, objects: List<String> = emptyList(), pattern: String = "", setup: ConnectionConfig.() -> Unit = {}) =
      Backups.nativeProblem(BackupRequest(ConnectionConfig().apply { this.kind = kind }.apply(setup), emptyMap(), objects, Path.of("x"), pattern = pattern))
    assertNull(problem(DataKind.POSTGRESQL))
    // A single-host SQL URL gives the native tool its address. A URL with two hosts does not.
    assertNull(problem(DataKind.POSTGRESQL) { url = "jdbc:postgresql://h/db" })
    assertNotNull(problem(DataKind.POSTGRESQL) { url = "jdbc:postgresql://h1,h2/db" })
    assertNotNull(problem(DataKind.MYSQL) { host = "a,b" })
    assertNull(problem(DataKind.MONGODB, listOf("orders")))
    assertNotNull(problem(DataKind.MONGODB, listOf("orders", "items")))
    assertNull(problem(DataKind.MONGODB) { url = "mongodb://h/db" })
    assertNull(problem(DataKind.REDIS, pattern = "*"))
    assertNotNull(problem(DataKind.REDIS, pattern = "user:*"))
    assertNotNull(problem(DataKind.SQLITE))
  }

  fun `test reads the address of a SQL URL`() {
    fun parts(kind: DataKind, text: String) = Backups.urlParts(ConnectionConfig().apply { this.kind = kind; url = text })
    assertEquals(Backups.UrlParts("127.0.0.1", 55433, "shop", "postgres", "p@ss"), parts(DataKind.POSTGRESQL, "postgresql://postgres:p%40ss@127.0.0.1:55433/shop?sslmode=disable"))
    assertEquals(Backups.UrlParts("db", 5432, "shop", "me", "x"), parts(DataKind.POSTGRESQL, "jdbc:postgresql://db/shop?user=me&password=x"))
    assertEquals(Backups.UrlParts("db", 3306, "app", null, null), parts(DataKind.MYSQL, "jdbc:mysql://db/app"))
    assertNull(parts(DataKind.POSTGRESQL, "jdbc:postgresql://a,b/shop"))
    assertNull(parts(DataKind.REDIS, "redis://h:6379"))
  }

  fun `test the passwords are never on the command line`() {
    val temp = Files.createTempDirectory("restudio-cmd")
    val file = Path.of("/tmp/out")
    val tool = Path.of("/bin/tool")
    fun check(command: NativeCommand) {
      assertFalse(command.args.toString(), command.args.any { it.contains("s3cr") })
      val holders = command.env.values + command.secretFiles.values
      assertTrue(command.toString(), holders.any { it.contains("s3cr") })
    }
    val dump = NativeCommands.pgDump(tool, endpoint, file, "Sales", listOf("Order"), BackupContent.SCHEMA, compress = true)
    check(dump)
    assertEquals(secret, dump.env["PGPASSWORD"])
    assertEquals("require", dump.env["PGSSLMODE"])
    assertTrue(dump.args.containsAll(listOf("--format=custom", "--schema-only", "--table=\"Sales\".\"Order\"", "--host=db.local", "--port=5433", "--dbname=shop")))
    assertTrue(NativeCommands.pgDump(tool, endpoint, file, "public", emptyList(), BackupContent.DATA, false).args.containsAll(listOf("--schema=\"public\"", "--data-only")))
    val restore = NativeCommands.pgRestore(tool, endpoint, file, clean = true, singleTransaction = true)
    check(restore)
    assertTrue(restore.args.containsAll(listOf("--clean", "--if-exists", "--single-transaction")))
    val psql = NativeCommands.psql(tool, endpoint, "my schema", singleTransaction = true)
    check(psql)
    assertTrue(psql.stdinFromFile)
    assertEquals("-c search_path=\"my\\ schema\"", psql.env["PGOPTIONS"])

    val mysqldump = NativeCommands.mysqldump(tool, endpoint, temp, listOf("orders"), BackupContent.DATA, mariaDb = false)
    check(mysqldump)
    assertTrue(mysqldump.stdoutToFile)
    assertEquals("--defaults-extra-file=${temp.resolve("client.cnf")}", mysqldump.args[1])
    assertTrue(mysqldump.args.containsAll(listOf("--no-create-info", "--ssl-mode=REQUIRED", "shop", "orders")))
    assertEquals("[client]\npassword=\"s3cr\\\"et pass\"\n", mysqldump.secretFiles.values.single())
    assertTrue(NativeCommands.mysql(tool, endpoint, temp, mariaDb = true).args.contains("--ssl"))
    check(NativeCommands.mysql(tool, endpoint, temp, mariaDb = true))

    val mongo = NativeCommands.mongodump(tool, endpoint, temp, file, "shop", "orders", gzip = true)
    check(mongo)
    assertTrue(mongo.args.containsAll(listOf("--db=shop", "--collection=orders", "--gzip", "--archive=$file")))
    assertEquals("mongodb://ada@db.local:5433/?authSource=admin&tls=true&tlsInsecure=true", NativeCommands.mongoUri(endpoint))
    assertTrue(mongo.secretFiles.values.single().contains("password: \"s3cr\\\"et pass\""))
    check(NativeCommands.mongorestore(tool, endpoint, temp, file, gzip = false, drop = true))
    assertEquals("mongodb://a%20b@h:1/?authSource=admin", NativeCommands.mongoUri(ToolEndpoint("h", 1, "a b", null, "")))

    val redis = NativeCommands.redisRdb(tool, endpoint, file)
    check(redis)
    assertEquals(secret, redis.env["REDISCLI_AUTH"])
    assertTrue(redis.args.containsAll(listOf("--rdb", file.toString(), "--tls", "--user", "ada")))
  }

  fun `test the runner pipes the output, logs the errors, deletes the secrets and kills on cancel`() {
    val folder = Files.createTempDirectory("restudio-run")
    val script = folder.resolve("tool.sh")
    Files.writeString(script, "#!/bin/sh\necho \"warn: \$(cat \"\$1\")\" >&2\ncat\n")
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
    val secretFile = folder.resolve("secret.cnf")
    val log = mutableListOf<String>()
    val out = ByteArrayOutputStream()
    val command = NativeCommand(listOf(script.toString(), secretFile.toString()), secretFiles = mapOf(secretFile to "pw"), stdoutToFile = true, stdinFromFile = true)
    val exit = NativeRunner.run(command, "INSERT 1;\n".byteInputStream(), out, { false }) { log += it }
    assertEquals(0, exit)
    assertEquals("INSERT 1;\n", out.toString())
    assertEquals(listOf("warn: pw"), log)
    assertFalse(Files.exists(secretFile))

    val sleeper = folder.resolve("sleep.sh")
    Files.writeString(sleeper, "#!/bin/sh\nsleep 30\n")
    Files.setPosixFilePermissions(sleeper, PosixFilePermissions.fromString("rwx------"))
    val start = System.currentTimeMillis()
    val stop = start + 500
    assertNull(NativeRunner.run(NativeCommand(listOf(sleeper.toString())), null, null, { System.currentTimeMillis() > stop }) {})
    assertTrue(System.currentTimeMillis() - start < 10_000)
    assertEquals(17, NativeRunner.version(tool(folder, "pg_dump"))!!.major)
  }

  fun `test the kinds of the backup files`() {
    fun kind(bytes: ByteArray) = BackupFiles.detect(bytes.inputStream())
    fun gzip(bytes: ByteArray) = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()
    assertEquals(BackupFileKind.PG_ARCHIVE, kind("PGDMP\u0001\u000e".toByteArray()).kind)
    assertEquals(BackupFileKind.SQL, kind("-- dump\nCREATE TABLE a (id int);".toByteArray()).kind)
    val gzSql = kind(gzip("CREATE TABLE a (id int);".toByteArray()))
    assertEquals(BackupFileKind.SQL, gzSql.kind)
    assertTrue(gzSql.gzip)
    assertEquals(BackupFileKind.REDIS_LINES, kind((RedisBackup.header() + "\n").toByteArray()).kind)
    assertEquals(BackupFileKind.REDIS_RDB, kind("REDIS0011".toByteArray()).kind)
    assertEquals(BackupFileKind.MONGO_ZIP, kind("PK\u0003\u0004".toByteArray()).kind)
    val archive = byteArrayOf(0x6d, 0xe2.toByte(), 0x99.toByte(), 0x81.toByte(), 0)
    assertEquals(BackupFileKind.MONGO_ARCHIVE, kind(archive).kind)
    assertEquals(BackupFileKind.MONGO_ARCHIVE, kind(gzip(archive)).kind)
  }

  fun `test the Redis lines keep the binary payload`() {
    val payload = ByteArray(256) { it.toByte() }
    val line = RedisBackup.encode(RedisBackup.Entry("user:1 ü", "hash", 1500, payload))
    val entry = RedisBackup.decode(line)!!
    assertEquals(listOf("user:1 ü", "hash", 1500L), listOf(entry.key, entry.type, entry.ttl))
    assertTrue(payload.contentEquals(entry.dump))
    assertNull(RedisBackup.decode(RedisBackup.header()))
    assertNull(RedisBackup.decode(""))
  }

  fun `test the tables of a SQL file and the drop statements`() {
    val text = "-- x\nCREATE TABLE \"customers\" (\n id int\n);\ncreate table if not exists `orders` (id int);\nCREATE TABLE public.items (id int);\nINSERT INTO a VALUES (1);\n"
    val tables = SqlCleaner.tables(text.reader().buffered())
    assertEquals(listOf("\"customers\"", "`orders`", "public.items"), tables)
    assertEquals(listOf("DROP TABLE IF EXISTS public.items CASCADE", "DROP TABLE IF EXISTS `orders` CASCADE", "DROP TABLE IF EXISTS \"customers\" CASCADE"),
                 SqlCleaner.dropStatements(tables, JdbcDialect.POSTGRESQL))
    val mysql = SqlCleaner.dropStatements(listOf("`a`"), JdbcDialect.MYSQL)
    assertEquals(listOf("SET FOREIGN_KEY_CHECKS = 0", "DROP TABLE IF EXISTS `a`", "SET FOREIGN_KEY_CHECKS = 1"), mysql)
  }

  fun `test the file names and the history`() {
    assertEquals(".dump", BackupFileNames.extension(DataKind.POSTGRESQL, native = true, compress = true))
    assertEquals(".sql.gz", BackupFileNames.extension(DataKind.MYSQL, native = true, compress = true))
    assertEquals(".zip", BackupFileNames.extension(DataKind.MONGODB, native = false, compress = true))
    assertEquals(".jsonl", BackupFileNames.extension(DataKind.REDIS, native = false, compress = false))
    assertEquals("/b/shop-1.dump", BackupFileNames.withExtension("/b/shop-1.sql.gz", ".dump"))
    assertEquals("/b/shop.v1.sql", BackupFileNames.withExtension("/b/shop.v1", ".sql"))

    val history = BackupHistory()
    repeat(BackupHistory.MAX_ENTRIES + 3) { history.add(BackupEntry("c1", "/b/$it.sql", it.toLong(), 10, "built-in", mapOf("schema" to "public"), "public")) }
    history.add(BackupEntry("c2", "/b/other.sql", 1, 10, "pg_dump 18.6"))
    val entries = history.entries("c1")
    assertEquals(BackupHistory.MAX_ENTRIES, entries.size)
    assertEquals("/b/${BackupHistory.MAX_ENTRIES + 2}.sql", entries.first().file)
    assertEquals(mapOf("schema" to "public"), entries.first().path)
    history.remove(entries.first())
    assertEquals(BackupHistory.MAX_ENTRIES - 1, history.entries("c1").size)
    assertEquals(1, history.entries("c2").size)
    assertEquals("", BackupHistory.decode("{\"connectionId\":\"c\",\"file\":\"f\",\"time\":1,\"size\":2,\"method\":\"m\"}")!!.scope)
    history.setToolPath("c1", " /opt/pg ")
    assertEquals("/opt/pg", history.toolPath("c1"))
    history.setToolPath("c1", "")
    assertEquals("", history.toolPath("c1"))
  }

  fun `test a built-in SQLite backup and restore with gzip`() {
    val folder = Files.createTempDirectory("restudio-backup-lite")
    val source = ConnectionConfig().apply { kind = DataKind.SQLITE; file = folder.resolve("a.db").toString() }
    val target = ConnectionConfig().apply { kind = DataKind.SQLITE; file = folder.resolve("b.db").toString() }
    val file = folder.resolve("a.sql.gz")
    val monitor = object : BackupMonitor {}
    source.kind.adapter().connect(source, null).use { session ->
      TransferScenario.fillShop(session, JdbcDialect.SQLITE)
      val result = Backups.backup(BackupRequest(source, emptyMap(), emptyList(), file, BackupMethod.AUTO, compress = true), session, null, monitor)
      assertTrue(result.log.joinToString("\n"), result.ok)
      assertEquals(Backups.BUILT_IN, result.method)
    }
    assertEquals(BackupFileKind.SQL, BackupFiles.detect(file).kind)
    assertTrue(BackupFiles.detect(file).gzip)
    target.kind.adapter().connect(target, null).use { session ->
      val restore = RestoreRequest(target, emptyMap(), file, clean = true)
      assertTrue(Backups.restore(restore, session, null, monitor).ok)
      TransferScenario.checkShop(session)
      // With "clean", a second restore drops the tables first, so the keys do not collide.
      val again = Backups.restore(restore, session, null, monitor)
      assertTrue(again.log.joinToString("\n"), again.ok)
      TransferScenario.checkShop(session)
      assertFalse(Backups.restore(restore.copy(clean = false), session, null, monitor).ok)
    }
    // A schema-only backup has no rows.
    val schemaOnly = folder.resolve("schema.sql")
    source.kind.adapter().connect(source, null).use { session ->
      assertTrue(Backups.backup(BackupRequest(source, emptyMap(), emptyList(), schemaOnly, BackupMethod.BUILT_IN, BackupContent.SCHEMA), session, null, monitor).ok)
    }
    val text = Files.readString(schemaOnly)
    assertTrue(text, text.contains("CREATE TABLE"))
    assertFalse(text, text.contains("INSERT INTO"))
  }
}
