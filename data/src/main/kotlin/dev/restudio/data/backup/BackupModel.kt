package dev.restudio.data.backup

import dev.restudio.data.model.ConnectionConfig
import java.io.BufferedInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPInputStream

/** How a backup or a restore runs. */
enum class BackupMethod {
  /** The native tool when it is on the computer and fits the server, else the built-in method. */
  AUTO,

  /** The native tool, for example `pg_dump`. Without the tool, the backup fails. */
  NATIVE,

  /** The built-in method of the plugin. It needs no tool on the computer. */
  BUILT_IN,
}

/** What a SQL backup contains. */
enum class BackupContent { ALL, SCHEMA, DATA }

/**
 * The settings of one backup. [path] is the tree path of the schema or the database. [objects] are the selected tables,
 * collections or Redis keys; an empty list is all of them, or the keys of [pattern] for Redis.
 */
data class BackupRequest(
  val config: ConnectionConfig,
  val path: Map<String, String>,
  val objects: List<String>,
  val file: Path,
  val method: BackupMethod = BackupMethod.AUTO,
  val content: BackupContent = BackupContent.ALL,
  val compress: Boolean = false,
  val pattern: String = "",
  /** The folder or the file of the native tool for this connection. Empty means the search in the usual places. */
  val toolPath: String = "",
)

/** The settings of one restore. [path] is the tree path of the target schema or database. */
data class RestoreRequest(
  val config: ConnectionConfig,
  val path: Map<String, String>,
  val file: Path,
  val method: BackupMethod = BackupMethod.AUTO,
  /** Drops the tables or the collections of the file first. For Redis it replaces the keys that exist. */
  val clean: Boolean = false,
  /** Runs the restore in one transaction where the database and the tool can do it. */
  val singleTransaction: Boolean = true,
  val toolPath: String = "",
)

/** The result of a backup or a restore. [method] is the name of the tool or of the built-in method. [log] has the notes and the error output of the tool. */
data class BackupResult(val method: String, val ok: Boolean, val log: List<String>, val rows: Long = -1, val cancelled: Boolean = false)

/** The kinds of backup file that a restore can read. */
enum class BackupFileKind {
  /** SQL statements, from the built-in method, `mysqldump` or `pg_dump` in plain format. */
  SQL,

  /** A `pg_dump` archive in custom format. Only `pg_restore` reads it. */
  PG_ARCHIVE,

  /** The built-in Redis backup: one JSON object for each key. */
  REDIS_LINES,

  /** A Redis RDB file of `redis-cli --rdb`. */
  REDIS_RDB,

  /** The built-in MongoDB backup: a ZIP file with Extended JSON lines. */
  MONGO_ZIP,

  /** An archive of `mongodump --archive`. Only `mongorestore` reads it. */
  MONGO_ARCHIVE,
}

/** The kind of a backup file and whether it is compressed with gzip. */
data class BackupFormat(val kind: BackupFileKind, val gzip: Boolean)

/** Reads the kind of a backup file from its first bytes. */
object BackupFiles {
  private const val HEAD = 512

  fun detect(file: Path): BackupFormat = Files.newInputStream(file).use { detect(it) }

  fun detect(input: InputStream): BackupFormat {
    val buffered = BufferedInputStream(input)
    buffered.mark(HEAD)
    val head = buffered.readNBytes(HEAD)
    buffered.reset()
    if (head.size >= 2 && head[0] == 0x1f.toByte() && head[1] == 0x8b.toByte()) {
      val inner = GZIPInputStream(buffered).readNBytes(HEAD)
      return BackupFormat(kind(inner), gzip = true)
    }
    return BackupFormat(kind(head), gzip = false)
  }

  private fun kind(head: ByteArray): BackupFileKind {
    val text = String(head, Charsets.ISO_8859_1)
    return when {
      text.startsWith("PGDMP") -> BackupFileKind.PG_ARCHIVE
      text.startsWith("REDIS") -> BackupFileKind.REDIS_RDB
      text.startsWith("PK") -> BackupFileKind.MONGO_ZIP
      head.size >= 4 && head[0] == 0x6d.toByte() && head[1] == 0xe2.toByte() && head[2] == 0x99.toByte() && head[3] == 0x81.toByte() -> BackupFileKind.MONGO_ARCHIVE
      text.trimStart().startsWith("{") && text.contains(RedisBackup.FORMAT) -> BackupFileKind.REDIS_LINES
      else -> BackupFileKind.SQL
    }
  }

  /** The input of [file], unpacked when it is compressed with gzip. */
  fun open(file: Path): InputStream {
    val input = BufferedInputStream(Files.newInputStream(file))
    input.mark(2)
    val first = input.read()
    val second = input.read()
    input.reset()
    return if (first == 0x1f && second == 0x8b) GZIPInputStream(input) else input
  }
}
