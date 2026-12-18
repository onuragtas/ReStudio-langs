package dev.restudio.data.jdbc

import dev.restudio.data.DataBundle
import dev.restudio.data.api.CompletionModel
import dev.restudio.data.api.DataAdapter
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.EditTarget
import dev.restudio.data.api.RowEdit
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.PlanNode
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.Relation
import dev.restudio.data.api.SqlStyle
import dev.restudio.data.console.ExplainPlan
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.TlsMode
import dev.restudio.data.net.LoginSource
import dev.restudio.data.model.TlsSupport
import dev.restudio.data.schema.SchemaObjects
import java.sql.Connection
import java.sql.Driver
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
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

    override fun tls(config: ConnectionConfig, properties: Properties) {
      properties["sslmode"] = when (config.tlsMode) {
        TlsMode.DISABLE -> "disable"
        TlsMode.REQUIRE -> "require"
        TlsMode.VERIFY -> "verify-full"
      }
      if (config.tlsMode == TlsMode.VERIFY) {
        // Without a CA file the driver reads ~/.postgresql/root.crt. The Java factory uses the system CAs instead.
        if (config.tlsCaFile.isNotEmpty()) properties["sslrootcert"] = config.tlsCaFile
        else properties["sslfactory"] = "org.postgresql.ssl.DefaultJavaSSLFactory"
      }
    }
  },
  MYSQL {
    override fun driver(): Driver = org.mariadb.jdbc.Driver()
    // MySQL 8 uses caching_sha2_password. Without TLS, the driver must get the RSA public key from the server.
    override fun url(config: ConnectionConfig) =
      "jdbc:mariadb://${config.host}:${config.port}/${config.database}?allowPublicKeyRetrieval=true&permitMysqlScheme=true"

    override fun tls(config: ConnectionConfig, properties: Properties) {
      properties["sslMode"] = when (config.tlsMode) {
        TlsMode.DISABLE -> "disable"
        TlsMode.REQUIRE -> "trust"
        TlsMode.VERIFY -> "verify-full"
      }
      if (config.tlsMode == TlsMode.VERIFY && config.tlsCaFile.isNotEmpty()) properties["serverSslCert"] = config.tlsCaFile
    }
  },
  SQLITE {
    override fun driver(): Driver = org.sqlite.JDBC()
    override fun url(config: ConnectionConfig) = "jdbc:sqlite:${config.file}"
    override fun tls(config: ConnectionConfig, properties: Properties) = Unit
  },

  /** The database field is the service name, for example `FREEPDB1`. With TLS the connection uses `tcps`. */
  ORACLE {
    override fun driver(): Driver = oracle.jdbc.OracleDriver()
    override fun url(config: ConnectionConfig): String {
      val protocol = if (config.tlsMode == TlsMode.DISABLE) "" else "tcps://"
      return "jdbc:oracle:thin:@$protocol${config.host}:${config.port}/${config.database.ifEmpty { "FREEPDB1" }}"
    }

    /** Oracle reads the CA from a key store, so a PEM CA file goes into a temporary PKCS12 store first. */
    override fun tls(config: ConnectionConfig, properties: Properties) {
      if (config.tlsMode == TlsMode.DISABLE) return
      properties["oracle.net.ssl_server_dn_match"] = (config.tlsMode == TlsMode.VERIFY).toString()
      if (config.tlsCaFile.isNotEmpty()) {
        properties["javax.net.ssl.trustStore"] = TlsSupport.pkcs12TrustStore(java.nio.file.Path.of(config.tlsCaFile)).toString()
        properties["javax.net.ssl.trustStoreType"] = "PKCS12"
        properties["javax.net.ssl.trustStorePassword"] = String(TlsSupport.TRUST_STORE_PASSWORD)
      }
    }
  },
  SQLSERVER {
    override fun driver(): Driver = com.microsoft.sqlserver.jdbc.SQLServerDriver()
    override fun url(config: ConnectionConfig): String {
      val database = config.database.takeIf { it.isNotEmpty() }?.let { ";databaseName=$it" }.orEmpty()
      return "jdbc:sqlserver://${config.host}:${config.port}$database;applicationName=ReStudio"
    }

    override fun tls(config: ConnectionConfig, properties: Properties) {
      // The driver encrypts by default since version 10, so "off" must say so.
      properties["encrypt"] = (config.tlsMode != TlsMode.DISABLE).toString()
      properties["trustServerCertificate"] = (config.tlsMode == TlsMode.REQUIRE).toString()
      if (config.tlsMode == TlsMode.VERIFY && config.tlsCaFile.isNotEmpty()) {
        properties["trustStore"] = TlsSupport.pkcs12TrustStore(java.nio.file.Path.of(config.tlsCaFile)).toString()
        properties["trustStoreType"] = "PKCS12"
        properties["trustStorePassword"] = String(TlsSupport.TRUST_STORE_PASSWORD)
      }
    }
  };

  /** True when the tree starts at the schemas of the database. */
  val hasSchemas: Boolean get() = this == POSTGRESQL || this == ORACLE || this == SQLSERVER

  abstract fun driver(): Driver
  abstract fun url(config: ConnectionConfig): String

  /** Puts the TLS settings of [config] into the driver properties. */
  abstract fun tls(config: ConnectionConfig, properties: Properties)
}

class JdbcAdapter(private val dialect: JdbcDialect) : DataAdapter {
  override fun connect(config: ConnectionConfig, password: String?): DataSession {
    val properties = Properties()
    // A native URL can hold the user and the password. Then they take the place of the fields.
    val target = if (config.usesUrl) NativeUrls.toJdbc(config.url.trim(), dialect) else null
    (target?.user ?: config.user).takeIf { it.isNotEmpty() }?.let { properties["user"] = it }
    // SQL Server takes the token of Entra ID in its own property, and then it takes no user.
    val isToken = dialect == JdbcDialect.SQLSERVER && config.login == LoginSource.ENTRA_ID
    if (isToken) properties.remove("user")
    // A password in the URL is older than the login source, so the source wins.
    val secret = if (config.login == LoginSource.PASSWORD) target?.password ?: password else password
    secret?.takeIf { it.isNotEmpty() }?.let { properties[if (isToken) "accessToken" else "password"] = it }
    if (config.login == LoginSource.KERBEROS) properties.putAll(kerberos())
    val url = if (target != null) userUrl(target.url) else dialect.url(config)
    // With a URL, the TLS setting "off" leaves the TLS parameters to the URL.
    if (!config.usesUrl || config.tlsMode != TlsMode.DISABLE) dialect.tls(config, properties)
    if (config.usesUrl && dialect == JdbcDialect.MYSQL && !config.url.contains("allowPublicKeyRetrieval")) {
      properties["allowPublicKeyRetrieval"] = "true"
    }
    // Without a name for the client, the driver of SQL Server asks the DNS for the name of this computer. In the IDE on macOS,
    // the answer can take longer than the login timeout, and then the connection always fails.
    if (dialect == JdbcDialect.SQLSERVER && !url.contains("workstationID", ignoreCase = true)) properties["workstationID"] = "ReStudio"
    val connection = dialect.driver().connect(url, properties)
                     ?: error(DataBundle.message("url.error.scheme", dialect.name.lowercase()))
    if (dialect == JdbcDialect.ORACLE) {
      // The driver sets the session number format from the JVM locale. In a Turkish or German IDE the decimal sign is
      // then ",", and a cell text such as "99.5" fails with ORA-01722. The console works with ".".
      connection.createStatement().use { it.execute("ALTER SESSION SET NLS_NUMERIC_CHARACTERS = '.,'") }
    }
    return JdbcSession(dialect, connection)
  }

  /** The drivers use the ticket of the [javax.security.auth.Subject] in which the connection opens. */
  private fun kerberos(): Map<String, String> = when (dialect) {
    JdbcDialect.POSTGRESQL -> mapOf("jaasLogin" to "false", "gsslib" to "gssapi")
    JdbcDialect.SQLSERVER -> mapOf("integratedSecurity" to "true", "authenticationScheme" to "JavaKerberos")
    JdbcDialect.ORACLE -> mapOf("oracle.net.authentication_services" to "(KERBEROS5)", "oracle.net.kerberos5_mutual_authentication" to "true")
    JdbcDialect.MYSQL, JdbcDialect.SQLITE -> emptyMap()
  }

  /**
   * The URL that the user typed, for example a multi-host PostgreSQL URL for a failover. The MariaDB driver takes a
   * `jdbc:mysql:` URL only with `permitMysqlScheme`, so the MySQL scheme changes to the MariaDB scheme.
   */
  private fun userUrl(url: String): String =
    if (dialect == JdbcDialect.MYSQL && url.startsWith("jdbc:mysql:")) "jdbc:mariadb:" + url.removePrefix("jdbc:mysql:") else url
}

class JdbcSession(val dialect: JdbcDialect, val connection: Connection) : DataSession {
  override val consoleExtension: String = "sql"

  private val meta = connection.metaData
  private val quote = meta.identifierQuoteString.trim().takeIf { it.isNotEmpty() } ?: "\""

  override fun children(parent: DataNode?): List<DataNode> = when (parent?.kind) {
    null -> topLevel()
    NodeKind.DATABASE, NodeKind.SCHEMA -> folders(parent.path)
    NodeKind.FOLDER -> when {
      SchemaObjects.isTableFolder(parent) -> SchemaObjects.tableFolderChildren(this, parent)
      SchemaObjects.isObjectFolder(parent) -> SchemaObjects.list(this, parent)
      else -> tables(parent)
    }
    // The columns, the keys, the indexes and the triggers of a table are in folders below it, like DataGrip.
    NodeKind.TABLE, NodeKind.VIEW -> SchemaObjects.tableFolders(this, parent)
    else -> emptyList()
  }

  private fun topLevel(): List<DataNode> = when (dialect) {
    // A PostgreSQL connection sees one database. The tree starts at its schemas.
    JdbcDialect.POSTGRESQL -> meta.schemas.use { rows ->
      rows.strings("TABLE_SCHEM")
        .filterNot { it.startsWith("pg_toast") || it.startsWith("pg_temp") }
        .sortedWith(compareBy({ it == "information_schema" || it.startsWith("pg_") }, { it }))
        .map { DataNode(NodeKind.SCHEMA, it, mapOf(SCHEMA to it)) } + SchemaObjects.topFolders(dialect)
    }
    // A MySQL catalog is a database.
    JdbcDialect.MYSQL -> meta.catalogs.use { rows ->
      rows.strings("TABLE_CAT").sortedWith(compareBy({ it in MYSQL_SYSTEM }, { it }))
        .map { DataNode(NodeKind.DATABASE, it, mapOf(CATALOG to it)) }
    }
    JdbcDialect.SQLITE -> folders(emptyMap())
    // Oracle and SQL Server have many system schemas. The tree shows only the user schemas, the own schema first.
    JdbcDialect.ORACLE, JdbcDialect.SQLSERVER -> {
      val own = connection.schema
      val catalog = if (dialect == JdbcDialect.SQLSERVER) connection.catalog else null
      userSchemas().sortedWith(compareBy({ it != own }, { it }))
        .map { DataNode(NodeKind.SCHEMA, it, listOfNotNull(catalog?.let { c -> CATALOG to c }, SCHEMA to it).toMap()) }
    }
  }

  /** The schemas that hold user data: no system schema. MySQL and SQLite have no schemas. */
  private fun userSchemas(): List<String> = when (dialect) {
    JdbcDialect.POSTGRESQL -> meta.schemas.use { rows -> rows.strings("TABLE_SCHEM").filterNot(::isSystemSchema) }
    // Oracle marks its own schemas. A user can see only the schemas that it has rights on.
    JdbcDialect.ORACLE -> connection.createStatement().use { statement ->
      statement.executeQuery("SELECT username FROM all_users WHERE oracle_maintained = 'N' ORDER BY username").use { it.strings("USERNAME") }
    }
    // The driver gives no rows for getSchemas(catalog, null); getSchemas() gives the schemas of the current database.
    JdbcDialect.SQLSERVER -> meta.schemas.use { rows ->
      rows.strings("TABLE_SCHEM").filterNot { it in SQLSERVER_SYSTEM || it.startsWith("db_") }
    }
    JdbcDialect.MYSQL, JdbcDialect.SQLITE -> emptyList()
  }

  /** The tables and the views, then the other objects of [SchemaObjects]. */
  private fun folders(path: Map<String, String>) = listOf(
    DataNode(NodeKind.FOLDER, DataBundle.message("node.tables"), path + (TYPE to "TABLE")),
    DataNode(NodeKind.FOLDER, DataBundle.message("node.views"), path + (TYPE to "VIEW")),
  ) + SchemaObjects.folders(dialect, path)

  private fun tables(folder: DataNode): List<DataNode> {
    val type = folder.path.getValue(TYPE)
    val types = if (type == "VIEW") VIEW_TYPES else TABLE_TYPES
    return meta.getTables(folder.path[CATALOG], folder.path[SCHEMA], "%", types).use { rows ->
      buildList {
        while (rows.next()) {
          val name = rows.getString("TABLE_NAME")
          // SQLite gives its own tables too.
          if (dialect == JdbcDialect.SQLITE && name.startsWith("sqlite_")) continue
          val kind = if (type == "VIEW") NodeKind.VIEW else NodeKind.TABLE
          add(DataNode(kind, name, folder.path + (TABLE to name), comment = rows.getString("REMARKS")?.takeIf { it.isNotBlank() }))
        }
      }.sortedBy { it.name.lowercase() }
    }
  }

  /** The columns of [table]. A column of the primary key has the kind [NodeKind.KEY]. */
  internal fun columns(table: DataNode): List<DataNode> {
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
          val scale = rows.getInt("DECIMAL_DIGITS")
          val dataType = rows.getInt("DATA_TYPE")
          val sized = when {
            dataType in SIZED_TYPES && size in 1 until UNLIMITED_SIZE -> "$type($size)"
            // A number without a precision has a size that no column has, for example 131089 in PostgreSQL.
            (dataType == Types.DECIMAL || dataType == Types.NUMERIC) && size in 1..MAX_PRECISION && scale in 0..size && '(' !in type ->
              type.substringBefore(' ') + (if (scale > 0) "($size,$scale)" else "($size)") + type.removePrefix(type.substringBefore(' '))
            else -> type
          }
          val notNull = rows.getInt("NULLABLE") == java.sql.DatabaseMetaData.columnNoNulls
          val detail = buildString {
            append(sized.lowercase())
            if (notNull) append(" not null")
          }
          val comment = rows.getString("REMARKS")?.takeIf { it.isNotBlank() }
          add(DataNode(if (name in keys) NodeKind.KEY else NodeKind.COLUMN, name, path, detail, leaf = true, comment = comment))
        }
      }
    }
  }

  /**
   * All tables and views with their columns, from two metadata calls. PostgreSQL gives the user schemas; MySQL gives the
   * current database. The system schemas are not included.
   */
  override fun completionModel(): CompletionModel {
    val catalog = if (dialect == JdbcDialect.MYSQL || dialect == JdbcDialect.SQLSERVER) connection.catalog else null
    // A dialect with schemas reads each user schema; the others read the whole current database once.
    val schemas: List<String?> = if (dialect.hasSchemas) userSchemas() else listOf(null)
    val tables = LinkedHashMap<Pair<String?, String>, MutableList<String>>()
    val views = HashSet<Pair<String?, String>>()
    for (schemaPattern in schemas) {
      meta.getTables(catalog, schemaPattern, "%", USER_TYPES).use { rows ->
        while (rows.next() && tables.size < MAX_COMPLETION_TABLES) {
          val schema = if (dialect.hasSchemas) rows.getString("TABLE_SCHEM") else null
          val name = rows.getString("TABLE_NAME")
          if (dialect == JdbcDialect.SQLITE && name.startsWith("sqlite_")) continue
          val key = schema to name
          tables[key] = mutableListOf()
          if (rows.getString("TABLE_TYPE").orEmpty().endsWith("VIEW")) views += key
        }
      }
    }
    var count = 0
    for (schemaPattern in schemas) {
      meta.getColumns(catalog, schemaPattern, "%", "%").use { rows ->
        while (rows.next() && count < MAX_COMPLETION_COLUMNS) {
          val schema = if (dialect.hasSchemas) rows.getString("TABLE_SCHEM") else null
          tables[schema to rows.getString("TABLE_NAME")]?.let {
            it += rows.getString("COLUMN_NAME")
            count++
          }
        }
      }
    }
    return CompletionModel(
      tables.map { (key, columns) -> CompletionModel.TableInfo(key.first, key.second, columns, key in views) },
      SqlKeywords.ALL,
      foreignKeys(catalog, tables.keys.filter { it !in views }.take(MAX_FOREIGN_KEY_TABLES)),
    )
  }

  /** The foreign keys of [tables]. Each table needs one metadata call, because some drivers need the table name. */
  private fun foreignKeys(catalog: String?, tables: List<Pair<String?, String>>): List<CompletionModel.ForeignKey> = tables.flatMap { (schema, table) ->
    runCatching {
      meta.getImportedKeys(catalog, schema, table).use { rows ->
        // A key of more columns has one row for each column, with the same key name.
        val parts = buildList {
          while (rows.next()) {
            add(listOf(rows.getString("FK_NAME") ?: rows.getString("PKTABLE_NAME"), rows.getString("PKTABLE_SCHEM"), rows.getString("PKTABLE_NAME"),
                       rows.getString("PKCOLUMN_NAME"), rows.getString("FKCOLUMN_NAME"), rows.getShort("KEY_SEQ").toString()))
          }
        }
        parts.groupBy { it[0] to it[2] }.values.map { columns ->
          val sorted = columns.sortedBy { it[5]?.toIntOrNull() ?: 0 }
          CompletionModel.ForeignKey(schema, table, sorted.map { it[4].orEmpty() }, sorted.first()[1].takeIf { dialect.hasSchemas }, sorted.first()[2].orEmpty(),
                                     sorted.map { it[3].orEmpty() })
        }
      }
    }.getOrDefault(emptyList())
  }

  private fun isSystemSchema(schema: String) = schema == "information_schema" || schema.startsWith("pg_")

  override fun previewQuery(node: DataNode): String? {
    val name = qualifiedName(node) ?: return null
    return when (dialect) {
      // The Oracle driver rejects a ";" at the end of a SQL statement.
      JdbcDialect.ORACLE -> "SELECT * FROM $name FETCH FIRST $PREVIEW_ROWS ROWS ONLY"
      JdbcDialect.SQLSERVER -> "SELECT TOP $PREVIEW_ROWS * FROM $name;"
      else -> "SELECT * FROM $name LIMIT $PREVIEW_ROWS;"
    }
  }

  /** The quoted name of a table or view node, or null for another node. */
  private fun qualifiedName(node: DataNode): String? {
    if (node.kind != NodeKind.TABLE && node.kind != NodeKind.VIEW) return null
    return listOfNotNull(node.path[CATALOG].takeIf { dialect == JdbcDialect.MYSQL }, node.path[SCHEMA], node.path[TABLE])
      .joinToString(".") { quoted(it) }
  }

  override fun pageQuery(node: DataNode, where: String, orderBy: String, limit: Int, offset: Long): String? {
    val name = qualifiedName(node) ?: return null
    val filter = where.trim().takeIf { it.isNotEmpty() }?.let { " WHERE $it" }.orEmpty()
    // Without an order the rows of a page can change place after an update. The primary key keeps them in place.
    val order = (orderBy.trim().ifEmpty { primaryKeyOrder(node) }).takeIf { it.isNotEmpty() }?.let { " ORDER BY $it" }
    return when (dialect) {
      JdbcDialect.ORACLE -> "SELECT * FROM $name$filter${order.orEmpty()} OFFSET $offset ROWS FETCH NEXT $limit ROWS ONLY"
      // SQL Server needs an ORDER BY for OFFSET.
      JdbcDialect.SQLSERVER -> "SELECT * FROM $name$filter${order ?: " ORDER BY (SELECT NULL)"} OFFSET $offset ROWS FETCH NEXT $limit ROWS ONLY"
      else -> "SELECT * FROM $name$filter${order.orEmpty()} LIMIT $limit OFFSET $offset"
    }
  }

  /** The quoted primary key columns of a table, joined with commas, or an empty text. */
  private fun primaryKeyOrder(node: DataNode): String {
    if (node.kind != NodeKind.TABLE) return ""
    val catalog = node.path[CATALOG] ?: if (dialect == JdbcDialect.SQLSERVER) connection.catalog else null
    return runCatching {
      meta.getPrimaryKeys(catalog, node.path[SCHEMA], node.path[TABLE]).use { rows ->
        buildList { while (rows.next()) add(rows.getShort("KEY_SEQ") to rows.getString("COLUMN_NAME")) }
      }.sortedBy { it.first }.joinToString(", ") { quoted(it.second) }
    }.getOrDefault("")
  }

  override fun countQuery(node: DataNode, where: String): String? {
    val name = qualifiedName(node) ?: return null
    val filter = where.trim().takeIf { it.isNotEmpty() }?.let { " WHERE $it" }.orEmpty()
    return "SELECT COUNT(*) FROM $name$filter"
  }

  /** An INSERT of [columns]. Without columns, the row gets the default of each column. */
  private fun insertSql(table: String, values: Map<String, SqlValues.Value>): String = when {
    values.isNotEmpty() -> "INSERT INTO $table (${values.keys.joinToString(", ") { quoted(it) }}) VALUES (${values.values.joinToString(", ") { it.placeholder }})"
    dialect == JdbcDialect.MYSQL -> "INSERT INTO $table () VALUES ()"
    else -> "INSERT INTO $table DEFAULT VALUES"
  }

  private fun quoted(name: String) = quote + name.replace(quote, quote + quote) + quote

  /** Oracle takes a PL/SQL block with its last ";", but a SQL statement without it. */
  private fun forDriver(text: String): String {
    val trimmed = text.trim()
    if (dialect != JdbcDialect.ORACLE || !trimmed.endsWith(";") || PLSQL_END.containsMatchIn(trimmed)) return trimmed
    return trimmed.removeSuffix(";").trimEnd()
  }

  /** The statement that runs now, for [cancel]. */
  @Volatile
  private var running: Statement? = null

  override fun cancel() {
    try {
      running?.cancel()
    }
    catch (_: SQLException) {
      // The statement ended before the cancel, or the driver cannot cancel it.
    }
  }

  override fun setAutoCommit(enabled: Boolean): Boolean {
    connection.autoCommit = enabled
    return true
  }

  override fun commit() {
    if (!connection.autoCommit) connection.commit()
  }

  override fun rollback() {
    if (!connection.autoCommit) connection.rollback()
  }

  override fun isAutoCommit(): Boolean = connection.autoCommit

  override fun isAlive(): Boolean = runCatching { !connection.isClosed && connection.isValid(ALIVE_SECONDS) }.getOrDefault(false)

  // MySQL and MariaDB read a backslash in a text as an escape, unless the server has NO_BACKSLASH_ESCAPES.
  override fun sqlStyle(): SqlStyle = SqlStyle(quote, backslashEscapes = dialect == JdbcDialect.MYSQL)

  override fun tableNode(target: EditTarget): DataNode? {
    val table = target.handle[TABLE] ?: return null
    return DataNode(NodeKind.TABLE, table, tablePath(target.handle[CATALOG], target.handle[SCHEMA], table))
  }

  /** The path of a table node, as the tree gives it. Thus the data editor of a table opens only once. */
  private fun tablePath(catalog: String?, schema: String?, table: String): Map<String, String> = buildMap {
    if (catalog != null && (dialect == JdbcDialect.MYSQL || dialect == JdbcDialect.SQLSERVER)) put(CATALOG, catalog)
    if (schema != null && dialect.hasSchemas) put(SCHEMA, schema)
    put(TYPE, "TABLE")
    put(TABLE, table)
  }

  override fun relations(node: DataNode): List<Relation> {
    if (node.kind != NodeKind.TABLE) return emptyList()
    val catalog = node.path[CATALOG] ?: if (dialect == JdbcDialect.SQLSERVER) connection.catalog else null
    val schema = node.path[SCHEMA]
    val table = node.path[TABLE] ?: return emptyList()
    val imported = runCatching { meta.getImportedKeys(catalog, schema, table).use(::relationRows) }.getOrDefault(emptyList())
    val exported = runCatching { meta.getExportedKeys(catalog, schema, table).use(::relationRows) }.getOrDefault(emptyList())
    return (imported + exported).distinct()
  }

  /** The rows of `getImportedKeys` or `getExportedKeys` as relations. A key of more columns has one row for each column. */
  private fun relationRows(rows: ResultSet): List<Relation> {
    data class Part(val name: String, val from: DataNode, val fromColumn: String, val to: DataNode, val toColumn: String, val seq: Int)
    val parts = buildList {
      while (rows.next()) {
        val fromTable = rows.getString("FKTABLE_NAME")
        val toTable = rows.getString("PKTABLE_NAME")
        val from = DataNode(NodeKind.TABLE, fromTable, tablePath(rows.getString("FKTABLE_CAT"), rows.getString("FKTABLE_SCHEM"), fromTable))
        val to = DataNode(NodeKind.TABLE, toTable, tablePath(rows.getString("PKTABLE_CAT"), rows.getString("PKTABLE_SCHEM"), toTable))
        val name = rows.getString("FK_NAME")?.takeIf { it.isNotEmpty() } ?: "$fromTable -> $toTable"
        add(Part(name, from, rows.getString("FKCOLUMN_NAME"), to, rows.getString("PKCOLUMN_NAME"), rows.getInt("KEY_SEQ")))
      }
    }
    return parts.groupBy { Triple(it.name, it.from, it.to) }.values.map { group ->
      val sorted = group.sortedBy { it.seq }
      Relation(sorted[0].name, sorted[0].from, sorted.map { it.fromColumn }, sorted[0].to, sorted.map { it.toColumn })
    }
  }

  override fun distinctQuery(node: DataNode, column: String, where: String, limit: Int): String? {
    val name = qualifiedName(node) ?: return null
    val filter = where.trim().takeIf { it.isNotEmpty() }?.let { " WHERE $it" }.orEmpty()
    val select = "SELECT DISTINCT ${quoted(column)} FROM $name$filter ORDER BY 1"
    return when (dialect) {
      JdbcDialect.ORACLE, JdbcDialect.SQLSERVER -> "$select OFFSET 0 ROWS FETCH NEXT $limit ROWS ONLY"
      else -> "$select LIMIT $limit"
    }
  }

  override fun explain(text: String, analyze: Boolean): PlanNode? {
    val query = forDriver(text).trim().removeSuffix(";").trimEnd()
    return when (dialect) {
      JdbcDialect.POSTGRESQL -> rolledBack(analyze) {
        val json = firstCell(if (analyze) "EXPLAIN (ANALYZE, FORMAT JSON) $query" else "EXPLAIN (FORMAT JSON) $query")
        json?.let(ExplainPlan::postgres)
      }
      // MySQL 8 gives a tree as text. MariaDB has no tree format, so it falls back to the rows of the plain EXPLAIN.
      JdbcDialect.MYSQL -> rolledBack(analyze) {
        val tree = runCatching { firstCell(if (analyze) "EXPLAIN ANALYZE $query" else "EXPLAIN FORMAT=TREE $query") }.getOrNull()
        tree?.let(ExplainPlan::mysqlTree) ?: ExplainPlan.mysqlRows(rows("EXPLAIN $query"))
      }
      // SQLite has no real times, so the analyze plan is the same plan.
      JdbcDialect.SQLITE -> ExplainPlan.sqlite(rows("EXPLAIN QUERY PLAN $query"))
      JdbcDialect.ORACLE, JdbcDialect.SQLSERVER -> null
    }
  }

  /** Runs [block] in a transaction that rolls back when [analyze] is true, because the analyze runs the statement. */
  private fun <T> rolledBack(analyze: Boolean, block: () -> T): T {
    if (!analyze || !connection.autoCommit) return block()
    connection.autoCommit = false
    try {
      return block()
    }
    finally {
      try {
        connection.rollback()
      }
      finally {
        connection.autoCommit = true
      }
    }
  }

  private fun firstCell(sql: String): String? = connection.createStatement().use { statement ->
    running = statement
    try {
      statement.executeQuery(sql).use { rows -> if (rows.next()) rows.getString(1) else null }
    }
    finally {
      running = null
    }
  }

  /** The rows of [sql] as maps from the column label to the value. */
  private fun rows(sql: String): List<Map<String, String?>> = connection.createStatement().use { statement ->
    running = statement
    try {
      statement.executeQuery(sql).use { rows ->
        val labels = (1..rows.metaData.columnCount).map { rows.metaData.getColumnLabel(it) }
        buildList { while (rows.next()) add(labels.indices.associate { labels[it] to rows.getString(it + 1) }) }
      }
    }
    finally {
      running = null
    }
  }

  @Volatile
  private var statementTimeout = 0

  override fun setStatementTimeout(seconds: Int) {
    statementTimeout = seconds.coerceAtLeast(0)
  }

  override fun execute(text: String): QueryResult {
    val start = System.nanoTime()
    connection.createStatement().use { statement ->
      // SQLite and some drivers do not take a timeout. The statement then runs without one.
      if (statementTimeout > 0) runCatching { statement.queryTimeout = statementTimeout }
      running = statement
      try {
        return execute(statement, text, start)
      }
      finally {
        running = null
      }
    }
  }

  private fun execute(statement: Statement, text: String, start: Long): QueryResult {
    statement.maxRows = MAX_ROWS + 1
    var hasRows = statement.execute(forDriver(text))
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
      val spatial = columns.indices.associateWith { SpatialValues.reader(dialect, rows.metaData.getColumnTypeName(it + 1).orEmpty()) }
      val data = mutableListOf<List<String?>>()
      while (data.size < MAX_ROWS && rows.next()) {
        // For a BOOLEAN of Oracle, getString gives "false" also for a null.
        data += columns.indices.map { i -> spatial[i]?.invoke(rows, i + 1) ?: rows.getString(i + 1).takeUnless { rows.wasNull() } }
      }
      val more = rows.next()
      val target = runCatching { editTarget(text, columns) }.getOrNull()
      return QueryResult.Table(columns, data, more, elapsed(start), target)
    }
  }

  /**
   * The table of a `SELECT ... FROM <one table>` result, when the result has its primary key. A join, a `GROUP BY`, a
   * `DISTINCT` or a `UNION` gives null, because then a result row is not one table row.
   */
  private fun editTarget(text: String, columns: List<String>): EditTarget? {
    val match = SINGLE_TABLE_SELECT.matchEntire(text.trim().removeSuffix(";").trim()) ?: return null
    if (NOT_ONE_ROW_PER_ROW.containsMatchIn(text)) return null
    // Oracle keeps an unquoted name in upper case.
    val parts = NAME.findAll(match.groupValues[1]).map { it.value }.map { part ->
      if (dialect == JdbcDialect.ORACLE && part.first() !in QUOTES) part.uppercase() else unquote(part)
    }.toList()
    val table = parts.last()
    val qualifier = parts.getOrNull(parts.size - 2)
    val catalog = when (dialect) {
      JdbcDialect.MYSQL -> qualifier ?: connection.catalog
      JdbcDialect.SQLSERVER -> connection.catalog
      else -> null
    }
    val schema = when (dialect) {
      JdbcDialect.POSTGRESQL, JdbcDialect.ORACLE, JdbcDialect.SQLSERVER -> qualifier ?: connection.schema
      else -> null
    }
    val keys = meta.getPrimaryKeys(catalog, schema, table).use { rows ->
      buildList { while (rows.next()) add(rows.getShort("KEY_SEQ") to rows.getString("COLUMN_NAME")) }
    }.sortedBy { it.first }.map { it.second }
    return editTarget(catalog, schema, table, columns, keys)
  }

  override fun editTarget(node: DataNode, columns: List<String>, keys: List<String>): EditTarget? =
    node.path[TABLE]?.let { editTarget(node.path[CATALOG], node.path[SCHEMA], it, columns, keys) }

  private fun editTarget(catalog: String?, schema: String?, table: String, columns: List<String>, keys: List<String>): EditTarget? {
    if (keys.isEmpty() || !columns.containsAll(keys) || columns.size != columns.toSet().size) return null
    val types = TableTypes(connection, dialect).read(catalog, schema, table, keys)
    val qualified = listOfNotNull(catalog.takeIf { dialect == JdbcDialect.MYSQL }, schema, table).joinToString(".") { quoted(it) }
    val handle = buildMap {
      put(QUALIFIED, qualified)
      put(TABLE, table)
      catalog?.let { put(CATALOG, it) }
      schema?.let { put(SCHEMA, it) }
    }
    return EditTarget(keys, columns.filter { it in types && it !in keys }.toSet(), handle, canInsert = true, types = types)
  }

  /**
   * Writes the edits in one transaction. The PostgreSQL values go as untyped parameters, so the server converts the text to
   * the column type. The other databases convert a text parameter themselves. [SqlValues] changes the texts that a database
   * reads in another way, for example a date of Oracle.
   *
   * In the manual commit mode, the edits join the open transaction and do not commit. An error then rolls back only
   * the edits, to a savepoint.
   */
  override fun applyEdits(target: EditTarget, edits: List<RowEdit>): Int {
    if (!connection.autoCommit) {
      val savepoint = connection.setSavepoint()
      try {
        return writeEdits(target, edits).also { runCatching { connection.releaseSavepoint(savepoint) } }
      }
      catch (e: Exception) {
        connection.rollback(savepoint)
        throw e
      }
    }
    connection.autoCommit = false
    try {
      return writeEdits(target, edits).also { connection.commit() }
    }
    catch (e: Exception) {
      connection.rollback()
      throw e
    }
    finally {
      connection.autoCommit = true
    }
  }

  private fun writeEdits(target: EditTarget, edits: List<RowEdit>): Int {
    val table = target.handle.getValue(QUALIFIED)
    var changed = 0
    fun values(row: Map<String, String?>) = row.mapValues { (column, value) -> SqlValues.of(dialect, target.types[column], value) }
    fun equal(row: Map<String, SqlValues.Value>) = row.entries.map { "${quoted(it.key)} = ${it.value.placeholder}" }
    for (edit in edits) {
      val key = values(edit.key)
      val where = equal(key).joinToString(" AND ")
      val (sql, values) = when (edit) {
        is RowEdit.Update -> {
          val changes = values(edit.changes)
          "UPDATE $table SET ${equal(changes).joinToString(", ")} WHERE $where" to changes.values + key.values
        }
        is RowEdit.Delete -> "DELETE FROM $table WHERE $where" to key.values.toList()
        is RowEdit.Insert -> values(edit.values).let { insertSql(table, it) to it.values.toList() }
      }
      connection.prepareStatement(sql).use { statement ->
        values.forEachIndexed { i, value -> bind(statement, i + 1, value) }
        val count = statement.executeUpdate()
        check(count == 1) { DataBundle.message("edit.error.rows", count) }
        changed += count
      }
    }
    return changed
  }

  private fun bind(statement: java.sql.PreparedStatement, index: Int, value: SqlValues.Value) = when {
    value.text == null -> statement.setNull(index, value.nullType)
    value.bit != null -> statement.setBoolean(index, value.bit)
    dialect == JdbcDialect.POSTGRESQL -> statement.setObject(index, value.text, Types.OTHER)
    else -> statement.setString(index, value.text)
  }

  /** Removes the quotes of a name. A doubled quote in the name stands for one quote. */
  private fun unquote(name: String): String = when (name.firstOrNull()) {
    '"' -> name.removeSurrounding("\"").replace("\"\"", "\"")
    '`' -> name.removeSurrounding("`").replace("``", "`")
    '[' -> name.removeSurrounding("[", "]")
    else -> name
  }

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
    private const val ALIVE_SECONDS = 5
    private const val MAX_COMPLETION_TABLES = 5000
    private const val MAX_FOREIGN_KEY_TABLES = 500
    private const val QUALIFIED = "qualified"
    /**
     * One part of a table name: a quoted name with doubled quotes inside, a bracketed name of SQL Server, or a plain
     * name with letters of any language.
     */
    private const val NAME_PATTERN = """(?:"(?:[^"]|"")+"|`(?:[^`]|``)+`|\[[^\]]+]|[\p{L}\p{N}_$#@]+)"""
    private val NAME = Regex(NAME_PATTERN)
    private val QUOTES = setOf('"', '`', '[')
    private val SINGLE_TABLE_SELECT = Regex(
      """(?is)select\s+.+?\s+from\s+($NAME_PATTERN(?:\s*\.\s*$NAME_PATTERN){0,2})""" +
      """(?:\s+(?:as\s+)?(?!where\b|order\b|limit\b|offset\b|fetch\b)[\p{L}\p{N}_]+)?(?:\s+(?:where|order|limit|offset|fetch)\b.*)?""")
    private val NOT_ONE_ROW_PER_ROW = Regex("""(?i)\b(join|group\s+by|distinct|union|intersect|except)\b""")
    private const val MAX_COMPLETION_COLUMNS = 100_000
    /**
     * The driver types of the tables folder. PostgreSQL gives the tables of pg_catalog as "SYSTEM TABLE" and a
     * partitioned table as "PARTITIONED TABLE". The MariaDB driver gives the information_schema tables as "SYSTEM VIEW".
     * A driver ignores a type that it does not know.
     */
    private val TABLE_TYPES = arrayOf("TABLE", "PARTITIONED TABLE", "FOREIGN TABLE", "SYSTEM TABLE")
    private val VIEW_TYPES = arrayOf("VIEW", "MATERIALIZED VIEW", "SYSTEM VIEW")

    /** The completion reads only the user schemas, so it needs no system type. */
    private val USER_TYPES = arrayOf("TABLE", "PARTITIONED TABLE", "FOREIGN TABLE", "VIEW", "MATERIALIZED VIEW")
    const val CATALOG = "catalog"
    const val SCHEMA = "schema"
    const val TABLE = "table"
    /** The path key of a folder: "TABLE" or "VIEW". */
    const val TYPE = "type"
    private val MYSQL_SYSTEM = setOf("information_schema", "mysql", "performance_schema", "sys")
    private val SQLSERVER_SYSTEM = setOf("sys", "INFORMATION_SCHEMA", "guest")
    private val PLSQL_END = Regex("""(?i)\bend\s*\w*\s*;$""")
    private const val MAX_PRECISION = 100
    private val SIZED_TYPES = setOf(Types.CHAR, Types.VARCHAR, Types.NCHAR, Types.NVARCHAR, Types.BINARY, Types.VARBINARY)
  }
}
