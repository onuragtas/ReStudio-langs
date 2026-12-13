package dev.restudio.data.backup

import com.intellij.util.EnvironmentUtil
import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataSession
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.WriteDecision
import dev.restudio.data.model.WriteGuard
import dev.restudio.data.mongo.MongoSession
import dev.restudio.data.redis.RedisSession
import dev.restudio.data.redis.inDatabase
import dev.restudio.data.schema.jdbc
import dev.restudio.data.ssh.TunneledSession
import dev.restudio.data.transfer.RedisTransfer
import dev.restudio.data.transfer.SqlDump
import dev.restudio.data.transfer.TransferActions
import dev.restudio.data.transfer.TransferMonitor
import dev.restudio.data.transfer.TransferSpec
import dev.restudio.data.transfer.TransferSummary
import dev.restudio.data.transfer.Transfers
import dev.restudio.data.transfer.mongo
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPOutputStream

/** The progress of a backup or a restore, with a log for the notes and the error output of a native tool. */
interface BackupMonitor : TransferMonitor {
  fun log(line: String) = Unit
}

/**
 * Backups and restores of the "B, mixed" plan: the native tool when it is on the computer and fits the server, else the
 * built-in method. The calls block, so do not call them on the EDT.
 */
object Backups {
  /** The name of the built-in method in the history and in the results. */
  const val BUILT_IN = "built-in"

  /** Finds the tools in the folders of the shell `PATH` of the IDE and in the usual install folders. */
  fun locator(): ToolLocator = ToolLocator(EnvironmentUtil.getValue("PATH") ?: System.getenv("PATH"))

  /** The native backup tool of [kind], or null when the kind has none. */
  fun backupTool(kind: DataKind): NativeTool? = when (kind) {
    DataKind.POSTGRESQL -> NativeTool.PG_DUMP
    DataKind.MYSQL -> NativeTool.MYSQLDUMP
    DataKind.MONGODB -> NativeTool.MONGODUMP
    DataKind.REDIS -> NativeTool.REDIS_CLI
    else -> null
  }

  /** True when a backup of [kind] can run. */
  fun supported(kind: DataKind): Boolean = Transfers.family(kind) != Transfers.Family.OTHER

  /** Why the native tool cannot make the backup of [request], or null when it can. */
  fun nativeProblem(request: BackupRequest): String? {
    val config = request.config
    val tool = backupTool(config.kind) ?: return DataBundle.message("backup.native.none", config.kind.displayName)
    return when {
      urlBlocks(config) -> DataBundle.message("backup.native.url", tool.command)
      !config.usesUrl && config.endpoints().size > 1 -> DataBundle.message("backup.native.cluster", tool.command)
      config.kind == DataKind.MONGODB && request.objects.size > 1 -> DataBundle.message("backup.native.collections", tool.command)
      config.kind == DataKind.REDIS && (request.objects.isNotEmpty() || request.pattern !in setOf("", "*")) -> DataBundle.message("backup.native.redis.keys")
      else -> null
    }
  }

  /** The choice of a backup or a restore: the tool to run, or null for the built-in method, and the notes for the log. */
  data class Choice(val tool: Path?, val notes: List<String>)

  /**
   * Chooses the native tool or the built-in method. [problem] says why the native tool cannot do the job. [autoNative]
   * is false when [BackupMethod.AUTO] must take the built-in method, for example for Redis. With [BackupMethod.NATIVE],
   * each problem is an error.
   */
  fun choose(method: BackupMethod, tool: NativeTool, problem: String?, path: Path?, check: VersionCheck?, autoNative: Boolean = true): Choice {
    val notFound = DataBundle.message("backup.native.missing", tool.command)
    return when (method) {
      BackupMethod.BUILT_IN -> Choice(null, emptyList())
      BackupMethod.NATIVE -> {
        if (problem != null) error(problem)
        if (path == null) error(notFound)
        if (check != null && !check.usable) error(check.message.orEmpty())
        Choice(path, listOfNotNull(check?.message))
      }
      BackupMethod.AUTO -> when {
        !autoNative -> Choice(null, emptyList())
        problem != null -> Choice(null, listOf(DataBundle.message("backup.note.builtin", problem)))
        path == null -> Choice(null, listOf(DataBundle.message("backup.note.builtin", notFound)))
        check != null && !check.usable -> Choice(null, listOf(DataBundle.message("backup.note.builtin", check.message.orEmpty())))
        else -> Choice(path, listOfNotNull(check?.message))
      }
    }
  }

  /** The version of the SQL server of [session], or null for another kind. */
  fun serverVersion(session: DataSession): ToolVersion? {
    val meta = session.jdbc()?.connection?.metaData ?: return null
    return runCatching {
      val text = meta.databaseProductVersion
      ToolVersion(meta.databaseMajorVersion, meta.databaseMinorVersion, text, text.contains("MariaDB", true) || meta.databaseProductName.contains("MariaDB", true))
    }.getOrNull()
  }

  /** The address of the tool: the local end of the SSH tunnel of [session], the host in the SQL URL, or the host of [config]. */
  fun endpoint(config: ConnectionConfig, session: DataSession, password: String?, database: String): ToolEndpoint {
    val tunnel = (session as? TunneledSession)?.tunnel
    val parts = if (config.kind != DataKind.MONGODB) urlParts(config) else null
    val (host, port) = when {
      tunnel != null -> "127.0.0.1" to tunnel.localPort
      parts != null -> parts.host to parts.port
      else -> config.endpoints().firstOrNull() ?: (config.host to config.port)
    }
    val url = if (config.kind == DataKind.MONGODB && config.usesUrl) config.url.trim() else ""
    val user = parts?.user?.takeIf { it.isNotEmpty() } ?: config.user
    val secret = password?.takeIf { it.isNotEmpty() } ?: parts?.password
    return ToolEndpoint(host, port, user, secret, database.ifEmpty { parts?.database.orEmpty() }, config.tlsMode, config.tlsCaFile, url)
  }

  /** The parts of a single-host SQL URL that a native tool needs. */
  data class UrlParts(val host: String, val port: Int, val database: String, val user: String?, val password: String?)

  /**
   * The host, the port, the database and the account in the SQL URL of [config], for example
   * `postgresql://user:secret@host:5432/shop` or `jdbc:mysql://host/shop?user=me`. Null when the connection has no URL,
   * or when the URL names more than one host.
   */
  fun urlParts(config: ConnectionConfig): UrlParts? {
    if (!config.usesUrl || config.kind !in setOf(DataKind.POSTGRESQL, DataKind.MYSQL)) return null
    val text = config.url.trim().removePrefix("jdbc:")
    val uri = runCatching { java.net.URI(text) }.getOrNull() ?: return null
    val host = uri.host?.removeSurrounding("[", "]") ?: return null
    val query = uri.rawQuery.orEmpty().split('&').filter { it.contains('=') }.associate {
      decode(it.substringBefore('=')) to decode(it.substringAfter('='))
    }
    val info = uri.rawUserInfo
    val user = info?.substringBefore(':')?.let(::decode) ?: query["user"]
    val password = info?.takeIf { it.contains(':') }?.substringAfter(':')?.let(::decode) ?: query["password"]
    val port = if (uri.port > 0) uri.port else config.kind.defaultPort
    return UrlParts(host, port, uri.path.orEmpty().removePrefix("/"), user, password)
  }

  private fun decode(text: String): String = java.net.URLDecoder.decode(text, Charsets.UTF_8)

  /** True when a native tool cannot use the address of [config]: a SQL URL that [urlParts] cannot read. */
  private fun urlBlocks(config: ConnectionConfig): Boolean = config.usesUrl && config.kind != DataKind.MONGODB && urlParts(config) == null

  /** The SQL database of [path], else of the connection. */
  private fun sqlDatabase(config: ConnectionConfig, session: DataSession, path: Map<String, String>): String =
    path[JdbcSession.CATALOG] ?: config.database.ifEmpty { null } ?: session.jdbc()?.connection?.catalog.orEmpty()

  private fun locate(method: BackupMethod, tool: NativeTool, toolPath: String): Path? =
    if (method == BackupMethod.BUILT_IN) null else locator().find(tool, toolPath)

  // The backup.

  /** Makes the backup of [request] with [session]. [password] is the password of the connection, for a native tool. */
  fun backup(request: BackupRequest, session: DataSession, password: String?, monitor: BackupMonitor): BackupResult {
    val kind = request.config.kind
    check(supported(kind)) { DataBundle.message("backup.native.none", kind.displayName) }
    val tool = backupTool(kind)
    val choice = if (tool == null) Choice(null, emptyList())
    else {
      val path = locate(request.method, tool, request.toolPath)
      val version = path?.let { NativeRunner.version(it) }
      val check = path?.let { VersionChecks.check(tool, version, serverVersion(session)) }
      choose(request.method, tool, nativeProblem(request), path, check, autoNative = kind != DataKind.REDIS)
    }
    choice.notes.forEach(monitor::log)
    val result = try {
      if (choice.tool != null) nativeBackup(request, session, password, choice.tool, monitor) else builtInBackup(request, session, monitor)
    }
    catch (e: Exception) {
      Files.deleteIfExists(request.file)
      throw e
    }
    if (result.cancelled) Files.deleteIfExists(request.file)
    return result.copy(log = choice.notes + result.log)
  }

  private fun nativeBackup(request: BackupRequest, session: DataSession, password: String?, tool: Path, monitor: BackupMonitor): BackupResult {
    val config = request.config
    val version = NativeRunner.version(tool)
    val temp = NativeRunner.tempFolder()
    val log = mutableListOf<String>()
    val record: (String) -> Unit = { line ->
      log += line
      monitor.log(line)
    }
    try {
      monitor.item(tool.fileName.toString(), 0, 1)
      val command = when (config.kind) {
        DataKind.POSTGRESQL -> NativeCommands.pgDump(tool, endpoint(config, session, password, sqlDatabase(config, session, request.path)), request.file,
                                                     request.path[JdbcSession.SCHEMA], request.objects, request.content, request.compress)
        DataKind.MYSQL -> NativeCommands.mysqldump(tool, endpoint(config, session, password, sqlDatabase(config, session, request.path)), temp,
                                                   request.objects, request.content, version?.mariaDb == true)
        DataKind.MONGODB -> NativeCommands.mongodump(tool, endpoint(config, session, password, ""), temp, request.file,
                                                     request.path[MongoSession.DATABASE] ?: config.database.ifEmpty { null }, request.objects.singleOrNull(), request.compress)
        DataKind.REDIS -> NativeCommands.redisRdb(tool, endpoint(config, session, password, ""), request.file)
        else -> error(DataBundle.message("backup.native.none", config.kind.displayName))
      }
      val exit = if (command.stdoutToFile) output(request.file, request.compress).use { NativeRunner.run(command, null, it, { monitor.cancelled }, record) }
      else NativeRunner.run(command, null, null, { monitor.cancelled }, record)
      val name = toolName(tool, version)
      if (exit == null) return BackupResult(name, false, log, cancelled = true)
      if (exit != 0) log += DataBundle.message("backup.native.exit", tool.fileName.toString(), exit)
      return BackupResult(name, exit == 0, log)
    }
    finally {
      temp.toFile().deleteRecursively()
    }
  }

  private fun builtInBackup(request: BackupRequest, session: DataSession, monitor: BackupMonitor): BackupResult {
    val config = request.config
    val notes = mutableListOf<String>()
    val summary: TransferSummary = when (Transfers.family(config.kind)) {
      Transfers.Family.SQL -> {
        val jdbc = session.jdbc() ?: error(DataBundle.message("schema.error.sql"))
        val path = sqlPath(jdbc, request.path, notes)
        output(request.file, request.compress).bufferedWriter().use { out ->
          SqlDump(jdbc, path, request.objects).write(out, monitor, schema = request.content != BackupContent.DATA, data = request.content != BackupContent.SCHEMA)
        }
      }
      Transfers.Family.REDIS -> {
        val keys = RedisTransfer(session, session, TransferSpec("", "", sourcePath = request.path, objects = request.objects, pattern = request.pattern)).keys()
        val target = session.inDatabase(request.path[RedisSession.DB]?.toIntOrNull())
        output(request.file, request.compress).bufferedWriter().use { out -> RedisBackup.write(target, keys, out, monitor) }
      }
      Transfers.Family.MONGO -> {
        val mongo = session.mongo() ?: error(DataBundle.message("transfer.error.kind"))
        val name = request.path[MongoSession.DATABASE] ?: config.database.ifEmpty { null } ?: error(DataBundle.message("transfer.error.database"))
        Files.newOutputStream(request.file).buffered().use { out -> MongoBackup.write(mongo.client.getDatabase(name), request.objects, out, monitor) }
      }
      Transfers.Family.OTHER -> error(DataBundle.message("backup.native.none", config.kind.displayName))
    }
    notes.forEach(monitor::log)
    return BackupResult(BUILT_IN, summary.failed.isEmpty() && !summary.cancelled, notes + TransferActions.summaryText(summary).lines(), summary.rows, summary.cancelled)
  }

  /**
   * The schema path of a built-in SQL backup. The built-in method writes one schema, so a path without a schema gets
   * the schema of the connection, with a note.
   */
  private fun sqlPath(jdbc: JdbcSession, path: Map<String, String>, notes: MutableList<String>): Map<String, String> = when (jdbc.dialect) {
    JdbcDialect.SQLITE -> emptyMap()
    JdbcDialect.MYSQL -> if (JdbcSession.CATALOG in path) path else mapOf(JdbcSession.CATALOG to jdbc.connection.catalog.orEmpty())
    else -> if (JdbcSession.SCHEMA in path) path
    else {
      val schema = jdbc.connection.schema ?: if (jdbc.dialect == JdbcDialect.POSTGRESQL) "public" else ""
      notes += DataBundle.message("backup.note.schema", schema)
      path + (JdbcSession.SCHEMA to schema)
    }
  }

  private fun output(file: Path, compress: Boolean): OutputStream {
    val out = Files.newOutputStream(file).buffered()
    return if (compress) GZIPOutputStream(out) else out
  }

  private fun toolName(tool: Path, version: ToolVersion?) = tool.fileName.toString() + (version?.let { " $it" } ?: "")

  // The restore.

  /** Restores the file of [request] into [session]. A read-only connection stops the restore. */
  fun restore(request: RestoreRequest, session: DataSession, password: String?, monitor: BackupMonitor): BackupResult {
    val config = request.config
    check(WriteGuard.decide(config, write = true) != WriteDecision.DENY) { DataBundle.message("connection.write.denied", config.name) }
    val format = BackupFiles.detect(request.file)
    val family = Transfers.family(config.kind)
    val fits = when (format.kind) {
      BackupFileKind.SQL -> family == Transfers.Family.SQL
      BackupFileKind.PG_ARCHIVE -> config.kind == DataKind.POSTGRESQL
      BackupFileKind.REDIS_LINES, BackupFileKind.REDIS_RDB -> family == Transfers.Family.REDIS
      BackupFileKind.MONGO_ZIP, BackupFileKind.MONGO_ARCHIVE -> family == Transfers.Family.MONGO
    }
    check(fits) { DataBundle.message("backup.error.kind", DataBundle.message("backup.format.${format.kind.name.lowercase()}"), config.kind.displayName) }
    return when (format.kind) {
      BackupFileKind.SQL -> restoreSql(request, session, password, monitor)
      BackupFileKind.PG_ARCHIVE -> restoreNative(request, session, password, monitor, NativeTool.PG_RESTORE, format)
      BackupFileKind.MONGO_ARCHIVE -> restoreNative(request, session, password, monitor, NativeTool.MONGORESTORE, format)
      BackupFileKind.REDIS_RDB -> error(DataBundle.message("backup.error.rdb"))
      BackupFileKind.REDIS_LINES -> {
        if (request.method == BackupMethod.NATIVE) monitor.log(DataBundle.message("backup.note.no.native"))
        val target = session.inDatabase(request.path[RedisSession.DB]?.toIntOrNull())
        val summary = BackupFiles.open(request.file).bufferedReader().use { RedisBackup.restore(target, it, request.clean, monitor) }
        builtInResult(summary, emptyList())
      }
      BackupFileKind.MONGO_ZIP -> {
        if (request.method == BackupMethod.NATIVE) monitor.log(DataBundle.message("backup.note.no.native"))
        val mongo = session.mongo() ?: error(DataBundle.message("transfer.error.kind"))
        val name = request.path[MongoSession.DATABASE] ?: MongoBackup.database(request.file) ?: error(DataBundle.message("transfer.error.database"))
        builtInResult(MongoBackup.restore(mongo.client.getDatabase(name), request.file, request.clean, monitor), emptyList())
      }
    }
  }

  private fun builtInResult(summary: TransferSummary, notes: List<String>) =
    BackupResult(BUILT_IN, summary.failed.isEmpty() && !summary.cancelled, notes + TransferActions.summaryText(summary).lines(), summary.rows, summary.cancelled)

  /** Restores an archive that only a native tool reads. */
  private fun restoreNative(request: RestoreRequest, session: DataSession, password: String?, monitor: BackupMonitor, tool: NativeTool, format: BackupFormat): BackupResult {
    val config = request.config
    if (request.method == BackupMethod.BUILT_IN) error(DataBundle.message("backup.error.needs.tool", tool.command))
    val problem = if (urlBlocks(config)) DataBundle.message("backup.native.url", tool.command) else null
    val path = locator().find(tool, request.toolPath)
    val version = path?.let { NativeRunner.version(it) }
    val choice = choose(BackupMethod.NATIVE, tool, problem, path, path?.let { VersionChecks.check(tool, version, serverVersion(session)) })
    val executable = choice.tool!!
    choice.notes.forEach(monitor::log)
    val temp = NativeRunner.tempFolder()
    val log = choice.notes.toMutableList()
    try {
      monitor.item(tool.command, 0, 1)
      val command = when (tool) {
        NativeTool.PG_RESTORE -> NativeCommands.pgRestore(executable, endpoint(config, session, password, sqlDatabase(config, session, request.path)), request.file,
                                                          request.clean, request.singleTransaction)
        else -> NativeCommands.mongorestore(executable, endpoint(config, session, password, ""), temp, request.file, format.gzip, request.clean)
      }
      val exit = NativeRunner.run(command, null, null, { monitor.cancelled }) { line ->
        log += line
        monitor.log(line)
      }
      val name = toolName(executable, version)
      if (exit == null) return BackupResult(name, false, log, cancelled = true)
      if (exit != 0) log += DataBundle.message("backup.native.exit", tool.command, exit)
      return BackupResult(name, exit == 0, log)
    }
    finally {
      temp.toFile().deleteRecursively()
    }
  }

  /** Restores a SQL file with `psql`, `mysql` or the built-in method. With [RestoreRequest.clean], the tables of the file are dropped first. */
  private fun restoreSql(request: RestoreRequest, session: DataSession, password: String?, monitor: BackupMonitor): BackupResult {
    val config = request.config
    val jdbc = session.jdbc() ?: error(DataBundle.message("schema.error.sql"))
    val notes = mutableListOf<String>()
    val tool = when (jdbc.dialect) {
      JdbcDialect.POSTGRESQL -> NativeTool.PSQL
      JdbcDialect.MYSQL -> NativeTool.MYSQL
      else -> null
    }
    val choice = if (tool == null) Choice(null, emptyList())
    else {
      val problem = when {
        urlBlocks(config) -> DataBundle.message("backup.native.url", tool.command)
        !config.usesUrl && config.endpoints().size > 1 -> DataBundle.message("backup.native.cluster", tool.command)
        else -> null
      }
      val path = locate(request.method, tool, request.toolPath)
      choose(request.method, tool, problem, path, null)
    }
    notes += choice.notes
    choice.notes.forEach(monitor::log)
    val schema = request.path[JdbcSession.SCHEMA]
    val catalog = request.path[JdbcSession.CATALOG]
    if (request.clean) {
      setTarget(jdbc, schema, catalog)
      val tables = BackupFiles.open(request.file).bufferedReader().use { SqlCleaner.tables(it) }
      for (sql in SqlCleaner.dropStatements(tables, jdbc.dialect)) {
        runCatching { jdbc.connection.createStatement().use { it.execute(sql) } }.onFailure { e ->
          if (jdbc.dialect != JdbcDialect.ORACLE) {
            notes += DataBundle.message("backup.note.drop", sql, e.message.orEmpty())
            monitor.log(notes.last())
          }
        }
      }
      if (!jdbc.connection.autoCommit) jdbc.connection.commit()
    }
    if (choice.tool != null && tool != null) {
      val version = NativeRunner.version(choice.tool)
      val temp = NativeRunner.tempFolder()
      val log = notes.toMutableList()
      try {
        monitor.item(tool.command, 0, 1)
        val database = sqlDatabase(config, session, request.path)
        val command = if (tool == NativeTool.PSQL) NativeCommands.psql(choice.tool, endpoint(config, session, password, database), schema, request.singleTransaction)
        else {
          if (request.singleTransaction) log += DataBundle.message("backup.note.mysql.transaction")
          NativeCommands.mysql(choice.tool, endpoint(config, session, password, database), temp, version?.mariaDb == true)
        }
        val exit = BackupFiles.open(request.file).use { input ->
          NativeRunner.run(command, input, null, { monitor.cancelled }) { line ->
            log += line
            monitor.log(line)
          }
        }
        val name = toolName(choice.tool, version)
        if (exit == null) return BackupResult(name, false, log, cancelled = true)
        if (exit != 0) log += DataBundle.message("backup.native.exit", tool.command, exit)
        return BackupResult(name, exit == 0, log)
      }
      finally {
        temp.toFile().deleteRecursively()
      }
    }
    setTarget(jdbc, schema, catalog)
    val text = BackupFiles.open(request.file).bufferedReader().use { it.readText() }
    val connection = jdbc.connection
    val auto = connection.autoCommit
    val summary = try {
      if (request.singleTransaction) {
        connection.autoCommit = false
        if (jdbc.dialect == JdbcDialect.MYSQL) notes += DataBundle.message("backup.note.mysql.transaction")
      }
      val result = SqlDump.load(jdbc, text, monitor)
      if (!connection.autoCommit && (result.failed.isNotEmpty() || result.cancelled)) connection.rollback()
      result
    }
    catch (e: Exception) {
      if (!connection.autoCommit) runCatching { connection.rollback() }
      throw e
    }
    finally {
      runCatching { connection.autoCommit = auto }
    }
    return builtInResult(summary, notes)
  }

  /** Makes the target schema or database the default of the connection, so the names without a schema of the file go there. */
  private fun setTarget(jdbc: JdbcSession, schema: String?, catalog: String?) {
    when (jdbc.dialect) {
      JdbcDialect.MYSQL -> catalog?.let { jdbc.connection.catalog = it }
      JdbcDialect.SQLITE -> Unit
      else -> schema?.let { jdbc.connection.schema = it }
    }
  }
}
