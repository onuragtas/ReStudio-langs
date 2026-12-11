package dev.restudio.data.jdbc

import dev.restudio.data.DataBundle
import dev.restudio.data.api.CompletionModel
import dev.restudio.data.api.DataAdapter
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.EditTarget
import dev.restudio.data.api.RowEdit
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.model.ConnectionConfig
import java.sql.Connection
import java.sql.Driver
import java.sql.ResultSet
import java.sql.Types
import java.util.Properties

/**
 * The differences between the SQL databases.
 *
 * The plugin creates the driver itself. `DriverManager` does not find a driver that a plugin class loader loads.
 */
enum class JdbcDialect {
  POSTGRESQL {
    override fun driver(): Driver = org.postgresql.Driver()
    override fun url(config: ConnectionConfig) =
      "jdbc:postgresql://${config.host}:${config.port}/${config.database.ifEmpty { "postgres" }}"
  },
  MYSQL {
    override fun driver(): Driver = org.mariadb.jdbc.Driver()
    // MySQL 8 uses caching_sha2_password. Without TLS, the driver must get the RSA public key from the server.
    override fun url(config: ConnectionConfig) =
      "jdbc:mariadb://${config.host}:${config.port}/${config.database}?allowPublicKeyRetrieval=true&permitMysqlScheme=true"
  },
  SQLITE {
    override fun driver(): Driver = org.sqlite.JDBC()
    override fun url(config: ConnectionConfig) = "jdbc:sqlite:${config.file}"
  };

  abstract fun driver(): Driver
  abstract fun url(config: ConnectionConfig): String
}

class JdbcAdapter(private val dialect: JdbcDialect) : DataAdapter {
  override fun connect(config: ConnectionConfig, password: String?): DataSession {
    val properties = Properties()
    if (config.user.isNotEmpty()) properties["user"] = config.user
    if (!password.isNullOrEmpty()) properties["password"] = password
    val connection = dialect.driver().connect(dialect.url(config), properties)
                     ?: error("The driver does not accept the URL ${dialect.url(config)}")
    return JdbcSession(dialect, connection)
  }
}

class JdbcSession(private val dialect: JdbcDialect, private val connection: Connection) : DataSession {
  override val consoleExtension: String = "sql"

  private val meta = connection.metaData
  private val quote = meta.identifierQuoteString.trim().takeIf { it.isNotEmpty() } ?: "\""

  override fun children(parent: DataNode?): List<DataNode> = when (parent?.kind) {
    null -> topLevel()
    NodeKind.DATABASE, NodeKind.SCHEMA -> folders(parent.path)
    NodeKind.FOLDER -> tables(parent)
    NodeKind.TABLE, NodeKind.VIEW -> columns(parent)
    else -> emptyList()
  }

  private fun topLevel(): List<DataNode> = when (dialect) {
    // A PostgreSQL connection sees one database. The tree starts at its schemas.
    JdbcDialect.POSTGRESQL -> meta.schemas.use { rows ->
      rows.strings("TABLE_SCHEM")
        .filterNot { it.startsWith("pg_toast") || it.startsWith("pg_temp") }
        .sortedWith(compareBy({ it == "information_schema" || it.startsWith("pg_") }, { it }))
        .map { DataNode(NodeKind.SCHEMA, it, mapOf(SCHEMA to it)) }
    }
    // A MySQL catalog is a database.
    JdbcDialect.MYSQL -> meta.catalogs.use { rows ->
      rows.strings("TABLE_CAT").sortedWith(compareBy({ it in MYSQL_SYSTEM }, { it }))
        .map { DataNode(NodeKind.DATABASE, it, mapOf(CATALOG to it)) }
    }
    JdbcDialect.SQLITE -> folders(emptyMap())
  }

  private fun folders(path: Map<String, String>) = listOf(
    DataNode(NodeKind.FOLDER, DataBundle.message("node.tables"), path + (TYPE to "TABLE")),
    DataNode(NodeKind.FOLDER, DataBundle.message("node.views"), path + (TYPE to "VIEW")),
  )

  private fun tables(folder: DataNode): List<DataNode> {
    val type = folder.path.getValue(TYPE)
    return meta.getTables(folder.path[CATALOG], folder.path[SCHEMA], "%", arrayOf(type)).use { rows ->
      buildList {
        while (rows.next()) {
          val name = rows.getString("TABLE_NAME")
          // SQLite gives its own tables too.
          if (dialect == JdbcDialect.SQLITE && name.startsWith("sqlite_")) continue
          val kind = if (type == "VIEW") NodeKind.VIEW else NodeKind.TABLE
          add(DataNode(kind, name, folder.path + (TABLE to name)))
        }
      }.sortedBy { it.name.lowercase() }
    }
  }

  private fun columns(table: DataNode): List<DataNode> {
    val path = table.path
    val keys = runCatching {
      meta.getPrimaryKeys(path[CATALOG], path[SCHEMA], path.getValue(TABLE)).use { it.strings("COLUMN_NAME").toSet() }
    }.getOrDefault(emptySet())
    return meta.getColumns(path[CATALOG], path[SCHEMA], path.getValue(TABLE), "%").use { rows ->
      buildList {
        while (rows.next()) {
          val name = rows.getString("COLUMN_NAME")
          val type = rows.getString("TYPE_NAME")
          val size = rows.getInt("COLUMN_SIZE")
          val sized = if (rows.getInt("DATA_TYPE") in SIZED_TYPES && size in 1 until Int.MAX_VALUE) "$type($size)" else type
          val notNull = rows.getInt("NULLABLE") == java.sql.DatabaseMetaData.columnNoNulls
          val detail = buildString {
            append(sized.lowercase())
            if (notNull) append(" not null")
          }
          add(DataNode(if (name in keys) NodeKind.KEY else NodeKind.COLUMN, name, path, detail, leaf = true))
        }
      }
    }
  }

  /**
   * All tables and views with their columns, from two metadata calls. PostgreSQL gives the user schemas; MySQL gives the
   * current database. The system schemas are not included.
   */
  override fun completionModel(): CompletionModel {
    val catalog = if (dialect == JdbcDialect.MYSQL) connection.catalog else null
    val tables = LinkedHashMap<Pair<String?, String>, MutableList<String>>()
    val views = HashSet<Pair<String?, String>>()
    meta.getTables(catalog, null, "%", arrayOf("TABLE", "VIEW")).use { rows ->
      while (rows.next() && tables.size < MAX_COMPLETION_TABLES) {
        val schema = if (dialect == JdbcDialect.POSTGRESQL) rows.getString("TABLE_SCHEM") else null
        val name = rows.getString("TABLE_NAME")
        if (schema != null && isSystemSchema(schema)) continue
        if (dialect == JdbcDialect.SQLITE && name.startsWith("sqlite_")) continue
        val key = schema to name
        tables[key] = mutableListOf()
        if (rows.getString("TABLE_TYPE") == "VIEW") views += key
      }
    }
    var count = 0
    meta.getColumns(catalog, null, "%", "%").use { rows ->
      while (rows.next() && count < MAX_COMPLETION_COLUMNS) {
        val schema = if (dialect == JdbcDialect.POSTGRESQL) rows.getString("TABLE_SCHEM") else null
        tables[schema to rows.getString("TABLE_NAME")]?.let {
          it += rows.getString("COLUMN_NAME")
          count++
        }
      }
    }
    return CompletionModel(
      tables.map { (key, columns) -> CompletionModel.TableInfo(key.first, key.second, columns, key in views) },
      SqlKeywords.ALL,
    )
  }

  private fun isSystemSchema(schema: String) = schema == "information_schema" || schema.startsWith("pg_")

  override fun previewQuery(node: DataNode): String? {
    if (node.kind != NodeKind.TABLE && node.kind != NodeKind.VIEW) return null
    val name = listOfNotNull(node.path[CATALOG].takeIf { dialect == JdbcDialect.MYSQL }, node.path[SCHEMA], node.path[TABLE])
      .joinToString(".") { quoted(it) }
    return "SELECT * FROM $name LIMIT $PREVIEW_ROWS;"
  }

  private fun quoted(name: String) = quote + name.replace(quote, quote + quote) + quote

  override fun execute(text: String): QueryResult {
    val start = System.nanoTime()
    connection.createStatement().use { statement ->
      statement.maxRows = MAX_ROWS + 1
      var hasRows = statement.execute(text)
      // A script can give an update count before its result set. Show the first result set.
      var updated = 0L
      while (!hasRows) {
        val count = statement.largeUpdateCount
        if (count == -1L) break
        updated += count
        hasRows = statement.moreResults
      }
      if (!hasRows) {
        return QueryResult.Message(DataBundle.message("result.updated", updated), elapsed(start))
      }
      statement.resultSet.use { rows ->
        val columns = (1..rows.metaData.columnCount).map { rows.metaData.getColumnLabel(it) }
        val data = mutableListOf<List<String?>>()
        while (data.size < MAX_ROWS && rows.next()) {
          data += columns.indices.map { rows.getString(it + 1) }
        }
        val more = rows.next()
        val target = runCatching { editTarget(text, columns) }.getOrNull()
        return QueryResult.Table(columns, data, more, elapsed(start), target)
      }
    }
  }

  /**
   * The table of a `SELECT ... FROM <one table>` result, when the result has its primary key. A join, a `GROUP BY`, a
   * `DISTINCT` or a `UNION` gives null, because then a result row is not one table row.
   */
  private fun editTarget(text: String, columns: List<String>): EditTarget? {
    val match = SINGLE_TABLE_SELECT.matchEntire(text.trim().removeSuffix(";").trim()) ?: return null
    if (NOT_ONE_ROW_PER_ROW.containsMatchIn(text)) return null
    val parts = match.groupValues[1].split('.').map { unquote(it) }
    val table = parts.last()
    val qualifier = parts.getOrNull(parts.size - 2)
    val catalog = when (dialect) {
      JdbcDialect.MYSQL -> qualifier ?: connection.catalog
      else -> null
    }
    val schema = when (dialect) {
      JdbcDialect.POSTGRESQL -> qualifier ?: connection.schema
      else -> null
    }
    val keys = meta.getPrimaryKeys(catalog, schema, table).use { rows ->
      buildList { while (rows.next()) add(rows.getShort("KEY_SEQ") to rows.getString("COLUMN_NAME")) }
    }.sortedBy { it.first }.map { it.second }
    if (keys.isEmpty() || !columns.containsAll(keys) || columns.size != columns.toSet().size) return null
    val tableColumns = meta.getColumns(catalog, schema, table, "%").use { it.strings("COLUMN_NAME").toSet() }
    val qualified = listOfNotNull(catalog.takeIf { dialect == JdbcDialect.MYSQL }, schema, table).joinToString(".") { quoted(it) }
    return EditTarget(keys, columns.filter { it in tableColumns && it !in keys }.toSet(), mapOf(QUALIFIED to qualified))
  }

  /**
   * Writes the edits in one transaction. The PostgreSQL values go as untyped parameters, so the server converts the text to
   * the column type. MySQL and SQLite convert a text parameter themselves.
   */
  override fun applyEdits(target: EditTarget, edits: List<RowEdit>): Int {
    val table = target.handle.getValue(QUALIFIED)
    val autoCommit = connection.autoCommit
    connection.autoCommit = false
    try {
      var changed = 0
      for (edit in edits) {
        val where = edit.key.keys.joinToString(" AND ") { "${quoted(it)} = ?" }
        val (sql, values) = when (edit) {
          is RowEdit.Update -> "UPDATE $table SET ${edit.changes.keys.joinToString(", ") { "${quoted(it)} = ?" }} WHERE $where" to
            edit.changes.values + edit.key.values
          is RowEdit.Delete -> "DELETE FROM $table WHERE $where" to edit.key.values.toList()
        }
        connection.prepareStatement(sql).use { statement ->
          values.forEachIndexed { i, value -> bind(statement, i + 1, value) }
          val count = statement.executeUpdate()
          check(count == 1) { DataBundle.message("edit.error.rows", count) }
          changed += count
        }
      }
      connection.commit()
      return changed
    }
    catch (e: Exception) {
      connection.rollback()
      throw e
    }
    finally {
      connection.autoCommit = autoCommit
    }
  }

  private fun bind(statement: java.sql.PreparedStatement, index: Int, value: String?) = when {
    value == null -> statement.setNull(index, Types.NULL)
    dialect == JdbcDialect.POSTGRESQL -> statement.setObject(index, value, Types.OTHER)
    else -> statement.setString(index, value)
  }

  private fun unquote(name: String) = name.trim().removeSurrounding("\"").removeSurrounding("`")

  private fun elapsed(start: Long) = (System.nanoTime() - start) / 1_000_000

  override fun close() {
    connection.close()
  }

  private fun ResultSet.strings(column: String): List<String> = buildList {
    while (next()) add(getString(column))
  }

  companion object {
    const val MAX_ROWS = 500
    const val PREVIEW_ROWS = 100
    private const val MAX_COMPLETION_TABLES = 5000
    private const val QUALIFIED = "qualified"
    private val SINGLE_TABLE_SELECT = Regex("""(?is)select\s+.+?\s+from\s+((?:[\w"`]+\.)?[\w"`]+)(?:\s+(?:as\s+)?(?!where\b|order\b|limit\b|offset\b)\w+)?(?:\s+(?:where|order|limit|offset)\b.*)?""")
    private val NOT_ONE_ROW_PER_ROW = Regex("""(?i)\b(join|group\s+by|distinct|union|intersect|except)\b""")
    private const val MAX_COMPLETION_COLUMNS = 100_000
    private const val CATALOG = "catalog"
    private const val SCHEMA = "schema"
    private const val TABLE = "table"
    private const val TYPE = "type"
    private val MYSQL_SYSTEM = setOf("information_schema", "mysql", "performance_schema", "sys")
    private val SIZED_TYPES = setOf(Types.CHAR, Types.VARCHAR, Types.NCHAR, Types.NVARCHAR, Types.BINARY, Types.VARBINARY)
  }
}
