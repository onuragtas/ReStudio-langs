package dev.restudio.data.backup

import dev.restudio.data.DataBundle
import dev.restudio.data.model.TlsMode
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path

/** The native tools that a backup or a restore can run. */
enum class NativeTool(val command: String) {
  PG_DUMP("pg_dump"),
  PG_RESTORE("pg_restore"),
  PSQL("psql"),
  MYSQLDUMP("mysqldump"),
  MYSQL("mysql"),
  MONGODUMP("mongodump"),
  MONGORESTORE("mongorestore"),
  REDIS_CLI("redis-cli"),
}

/**
 * Finds a native tool. The search order is: the folder of [override], the folders of [pathVariable], then the usual
 * install folders under [root] (Homebrew, Postgres.app, the MySQL installer and the Linux packages).
 */
class ToolLocator(private val pathVariable: String?, private val root: Path = Path.of("/")) {
  fun find(tool: NativeTool, override: String = ""): Path? = folders(override).firstNotNullOfOrNull { folder -> executable(folder, tool) }

  /** The folders of the search, in order. */
  fun folders(override: String = ""): List<Path> {
    val result = LinkedHashSet<Path>()
    override.trim().takeIf { it.isNotEmpty() }?.let { Path.of(it) }?.let { result.add(if (Files.isDirectory(it)) it else it.parent ?: it) }
    pathVariable.orEmpty().split(java.io.File.pathSeparatorChar).filter { it.isNotBlank() }.forEach { result.add(Path.of(it)) }
    for (pattern in INSTALL_FOLDERS) result.addAll(expand(pattern))
    return result.toList()
  }

  /** The folders of [pattern] under [root]. A `*` in one part of the pattern matches the start of a folder name; the newest version comes first. */
  private fun expand(pattern: String): List<Path> {
    var current = listOf(root)
    for (part in pattern.split('/').filter { it.isNotEmpty() }) {
      current = current.flatMap { folder ->
        if (!part.contains('*')) listOf(folder.resolve(part))
        else {
          val prefix = part.substringBefore('*')
          val children = runCatching { Files.list(folder).use { stream -> stream.filter { Files.isDirectory(it) }.toList() } }.getOrDefault(emptyList())
          children.filter { it.fileName.toString().startsWith(prefix) }.sortedWith(compareByDescending<Path> { versionKey(it.fileName.toString()) })
        }
      }
    }
    return current.filter { Files.isDirectory(it) }
  }

  private fun executable(folder: Path, tool: NativeTool): Path? =
    listOf(tool.command, tool.command + ".exe").map { folder.resolve(it) }.firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }

  companion object {
    /** The usual install folders, relative to the root of the file system. */
    val INSTALL_FOLDERS = listOf(
      "opt/homebrew/bin",
      "usr/local/bin",
      "opt/homebrew/opt/libpq/bin",
      "opt/homebrew/opt/libpq@*/bin",
      "opt/homebrew/opt/postgresql@*/bin",
      "opt/homebrew/opt/mysql-client/bin",
      "opt/homebrew/opt/mysql-client@*/bin",
      "opt/homebrew/opt/mysql@*/bin",
      "opt/homebrew/opt/mariadb@*/bin",
      "opt/homebrew/opt/mongodb-database-tools/bin",
      "usr/local/opt/libpq/bin",
      "usr/local/opt/mysql-client/bin",
      "usr/local/mysql/bin",
      "Applications/Postgres.app/Contents/Versions/latest/bin",
      "Applications/Postgres.app/Contents/Versions/*/bin",
      "usr/lib/postgresql/*/bin",
      "usr/bin",
    )

    /** A sort key that puts `postgresql@17` after `postgresql@9`: the numbers of the name, as numbers. */
    private fun versionKey(name: String): String = Regex("\\d+").findAll(name).joinToString(".") { it.value.padStart(6, '0') }
  }
}

/** The version of a tool or a server. [mariaDb] is true for a MariaDB client or server. */
data class ToolVersion(val major: Int, val minor: Int, val text: String, val mariaDb: Boolean = false) {
  override fun toString(): String = "$major.$minor"

  companion object {
    private val NUMBER = Regex("""(\d+)\.(\d+)""")
    private val DISTRIB = Regex("""Distrib\s+(\d+)\.(\d+)""")
    private val FROM = Regex("""from\s+(\d+)\.(\d+)""")

    /** Reads the output of `<tool> --version`, for example `pg_dump (PostgreSQL) 18.6`. */
    fun parse(output: String): ToolVersion? {
      val line = output.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: return null
      val match = DISTRIB.find(line) ?: FROM.find(line) ?: NUMBER.find(line) ?: return null
      return ToolVersion(match.groupValues[1].toInt(), match.groupValues[2].toInt(), line, line.contains("MariaDB", ignoreCase = true))
    }
  }
}

/** The result of the check of a tool version against the server version. [message] is null when all is good. */
data class VersionCheck(val usable: Boolean, val message: String?)

object VersionChecks {
  /**
   * Checks [tool] against the server. `pg_dump` and `pg_restore` cannot read a server of a newer major version. A
   * MySQL tool with a MariaDB server, or the opposite, can work but gets a warning.
   */
  fun check(tool: NativeTool, toolVersion: ToolVersion?, server: ToolVersion?): VersionCheck {
    if (toolVersion == null || server == null) return VersionCheck(true, null)
    return when (tool) {
      NativeTool.PG_DUMP, NativeTool.PG_RESTORE ->
        if (toolVersion.major < server.major) VersionCheck(false, DataBundle.message("backup.version.old", tool.command, toolVersion, server))
        else VersionCheck(true, null)
      NativeTool.MYSQLDUMP, NativeTool.MYSQL -> when {
        toolVersion.mariaDb != server.mariaDb -> VersionCheck(true, DataBundle.message("backup.version.flavor", tool.command, toolVersion.text))
        !server.mariaDb && toolVersion.major < server.major -> VersionCheck(true, DataBundle.message("backup.version.old", tool.command, toolVersion, server))
        else -> VersionCheck(true, null)
      }
      else -> VersionCheck(true, null)
    }
  }
}

/**
 * The address and the account that a native tool uses. [host] and [port] are the local end of the SSH tunnel when the
 * connection has one. [url] is a MongoDB connection string of the connection, if it has one.
 */
data class ToolEndpoint(
  val host: String,
  val port: Int,
  val user: String,
  val password: String?,
  val database: String,
  val tls: TlsMode = TlsMode.DISABLE,
  val caFile: String = "",
  val url: String = "",
)

/**
 * A command line of a native tool. The password is never in [args]: it is in [env] or in one of [secretFiles], which
 * the runner writes before the start and deletes after the end.
 */
data class NativeCommand(
  val args: List<String>,
  val env: Map<String, String> = emptyMap(),
  val secretFiles: Map<Path, String> = emptyMap(),
  /** True when the tool writes the backup to its standard output. */
  val stdoutToFile: Boolean = false,
  /** True when the tool reads the backup from its standard input. */
  val stdinFromFile: Boolean = false,
)

/** Builds the command lines of the native tools. [temp] is a private folder for the option files. */
object NativeCommands {
  fun pgDump(tool: Path, endpoint: ToolEndpoint, file: Path, schema: String?, tables: List<String>, content: BackupContent, compress: Boolean): NativeCommand {
    val args = mutableListOf(tool.toString(), "--format=custom", "--no-password", "--compress=${if (compress) 6 else 0}", "--file=$file")
    args += pgConnection(endpoint)
    when (content) {
      BackupContent.SCHEMA -> args += "--schema-only"
      BackupContent.DATA -> args += "--data-only"
      BackupContent.ALL -> Unit
    }
    if (tables.isEmpty() && schema != null) args += "--schema=${pgName(schema)}"
    tables.forEach { args += "--table=" + (schema?.let { s -> pgName(s) + "." } ?: "") + pgName(it) }
    return NativeCommand(args, pgEnv(endpoint, null))
  }

  fun pgRestore(tool: Path, endpoint: ToolEndpoint, file: Path, clean: Boolean, singleTransaction: Boolean): NativeCommand {
    val args = mutableListOf(tool.toString(), "--no-password", "--no-owner", "--exit-on-error")
    args += pgConnection(endpoint)
    if (clean) args += listOf("--clean", "--if-exists")
    if (singleTransaction) args += "--single-transaction"
    args += file.toString()
    return NativeCommand(args, pgEnv(endpoint, null))
  }

  /** `psql` reads the SQL file from its standard input. [schema] goes into the search path, so names without a schema go there. */
  fun psql(tool: Path, endpoint: ToolEndpoint, schema: String?, singleTransaction: Boolean): NativeCommand {
    val args = mutableListOf(tool.toString(), "--no-password", "--quiet", "--no-psqlrc", "--set=ON_ERROR_STOP=1")
    args += pgConnection(endpoint)
    if (singleTransaction) args += "--single-transaction"
    return NativeCommand(args, pgEnv(endpoint, schema), stdinFromFile = true)
  }

  private fun pgConnection(endpoint: ToolEndpoint) =
    listOf("--host=${endpoint.host}", "--port=${endpoint.port}", "--username=${endpoint.user}", "--dbname=${endpoint.database}")

  private fun pgEnv(endpoint: ToolEndpoint, schema: String?): Map<String, String> = buildMap {
    endpoint.password?.let { put("PGPASSWORD", it) }
    put("PGCONNECT_TIMEOUT", "15")
    put("PGSSLMODE", when (endpoint.tls) {
      TlsMode.DISABLE -> "disable"
      TlsMode.REQUIRE -> "require"
      TlsMode.VERIFY -> "verify-full"
    })
    if (endpoint.tls == TlsMode.VERIFY && endpoint.caFile.isNotEmpty()) put("PGSSLROOTCERT", endpoint.caFile)
    if (schema != null) put("PGOPTIONS", "-c search_path=" + pgName(schema).replace("\\", "\\\\").replace(" ", "\\ "))
  }

  /** A PostgreSQL name for a pattern of `pg_dump`: in double quotes, so the case stays. */
  fun pgName(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""

  fun mysqldump(tool: Path, endpoint: ToolEndpoint, temp: Path, tables: List<String>, content: BackupContent, mariaDb: Boolean): NativeCommand {
    val options = temp.resolve("client.cnf")
    val args = mutableListOf(tool.toString(), "--defaults-extra-file=$options")
    args += mysqlConnection(endpoint, mariaDb)
    args += listOf("--single-transaction", "--routines", "--triggers", "--hex-blob", "--default-character-set=utf8mb4")
    when (content) {
      BackupContent.SCHEMA -> args += "--no-data"
      BackupContent.DATA -> args += "--no-create-info"
      BackupContent.ALL -> Unit
    }
    args += endpoint.database
    args += tables
    return NativeCommand(args, secretFiles = mapOf(options to mysqlOptions(endpoint)), stdoutToFile = true)
  }

  fun mysql(tool: Path, endpoint: ToolEndpoint, temp: Path, mariaDb: Boolean): NativeCommand {
    val options = temp.resolve("client.cnf")
    val args = mutableListOf(tool.toString(), "--defaults-extra-file=$options")
    args += mysqlConnection(endpoint, mariaDb)
    args += listOf("--default-character-set=utf8mb4", endpoint.database)
    return NativeCommand(args, secretFiles = mapOf(options to mysqlOptions(endpoint)), stdinFromFile = true)
  }

  private fun mysqlConnection(endpoint: ToolEndpoint, mariaDb: Boolean): List<String> {
    val args = mutableListOf("--host=${endpoint.host}", "--port=${endpoint.port}", "--user=${endpoint.user}", "--protocol=TCP")
    if (mariaDb) {
      when (endpoint.tls) {
        TlsMode.DISABLE -> args += "--skip-ssl"
        TlsMode.REQUIRE -> args += "--ssl"
        TlsMode.VERIFY -> args += listOf("--ssl", "--ssl-verify-server-cert")
      }
    }
    else {
      args += "--ssl-mode=" + when (endpoint.tls) {
        TlsMode.DISABLE -> "DISABLED"
        TlsMode.REQUIRE -> "REQUIRED"
        TlsMode.VERIFY -> "VERIFY_IDENTITY"
      }
    }
    if (endpoint.tls == TlsMode.VERIFY && endpoint.caFile.isNotEmpty()) args += "--ssl-ca=${endpoint.caFile}"
    return args
  }

  /** The option file of the MySQL tools. It holds the password, so it is not on the command line. */
  private fun mysqlOptions(endpoint: ToolEndpoint): String =
    "[client]\npassword=\"" + endpoint.password.orEmpty().replace("\\", "\\\\").replace("\"", "\\\"") + "\"\n"

  fun mongodump(tool: Path, endpoint: ToolEndpoint, temp: Path, file: Path, database: String?, collection: String?, gzip: Boolean): NativeCommand {
    val config = temp.resolve("mongo.yaml")
    val args = mutableListOf(tool.toString(), "--config=$config", "--archive=$file")
    if (gzip) args += "--gzip"
    database?.let { args += "--db=$it" }
    collection?.let { args += "--collection=$it" }
    return NativeCommand(args, secretFiles = mapOf(config to mongoConfig(endpoint)))
  }

  fun mongorestore(tool: Path, endpoint: ToolEndpoint, temp: Path, file: Path, gzip: Boolean, drop: Boolean): NativeCommand {
    val config = temp.resolve("mongo.yaml")
    val args = mutableListOf(tool.toString(), "--config=$config", "--archive=$file")
    if (gzip) args += "--gzip"
    if (drop) args += "--drop"
    return NativeCommand(args, secretFiles = mapOf(config to mongoConfig(endpoint)))
  }

  /** The YAML config of the MongoDB tools: the connection string and the password. */
  private fun mongoConfig(endpoint: ToolEndpoint): String = buildString {
    append("uri: ").append(yaml(mongoUri(endpoint))).append('\n')
    if (endpoint.url.isEmpty() && endpoint.user.isNotEmpty()) append("password: ").append(yaml(endpoint.password.orEmpty())).append('\n')
  }

  /** The connection string of the MongoDB tools. It has the user, but not the password. */
  fun mongoUri(endpoint: ToolEndpoint): String {
    if (endpoint.url.isNotEmpty()) return endpoint.url
    val user = endpoint.user.takeIf { it.isNotEmpty() }?.let { encode(it) + "@" }.orEmpty()
    val options = mutableListOf<String>()
    if (endpoint.user.isNotEmpty()) options += "authSource=admin"
    when (endpoint.tls) {
      TlsMode.DISABLE -> Unit
      TlsMode.REQUIRE -> options += listOf("tls=true", "tlsInsecure=true")
      TlsMode.VERIFY -> {
        options += "tls=true"
        if (endpoint.caFile.isNotEmpty()) options += "tlsCAFile=" + encode(endpoint.caFile)
      }
    }
    return "mongodb://$user${endpoint.host}:${endpoint.port}/" + options.joinToString("&").let { if (it.isEmpty()) "" else "?$it" }
  }

  /** `redis-cli --rdb` copies the RDB file of the server. The password goes through `REDISCLI_AUTH`. */
  fun redisRdb(tool: Path, endpoint: ToolEndpoint, file: Path): NativeCommand {
    val args = mutableListOf(tool.toString(), "-h", endpoint.host, "-p", endpoint.port.toString())
    if (endpoint.user.isNotEmpty()) args += listOf("--user", endpoint.user)
    when (endpoint.tls) {
      TlsMode.DISABLE -> Unit
      TlsMode.REQUIRE -> args += listOf("--tls", "--insecure")
      TlsMode.VERIFY -> {
        args += "--tls"
        if (endpoint.caFile.isNotEmpty()) args += listOf("--cacert", endpoint.caFile)
      }
    }
    args += listOf("--rdb", file.toString())
    return NativeCommand(args, endpoint.password?.takeIf { it.isNotEmpty() }?.let { mapOf("REDISCLI_AUTH" to it) }.orEmpty())
  }

  private fun encode(text: String): String = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

  private fun yaml(text: String): String = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
