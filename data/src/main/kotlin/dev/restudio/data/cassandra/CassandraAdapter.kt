package dev.restudio.data.cassandra

import com.datastax.oss.driver.api.core.CqlIdentifier
import com.datastax.oss.driver.api.core.CqlSession
import com.datastax.oss.driver.api.core.config.DefaultDriverOption
import com.datastax.oss.driver.api.core.config.DriverConfigLoader
import com.datastax.oss.driver.api.core.cql.SimpleStatement
import com.datastax.oss.driver.api.core.metadata.schema.TableMetadata
import com.datastax.oss.driver.api.core.type.DataType
import com.datastax.oss.driver.api.core.type.DataTypes
import com.datastax.oss.driver.api.core.type.codec.registry.CodecRegistry
import com.datastax.oss.driver.internal.core.loadbalancing.DcInferringLoadBalancingPolicy
import com.datastax.oss.driver.api.core.ssl.ProgrammaticSslEngineFactory
import dev.restudio.data.DataBundle
import dev.restudio.data.api.CompletionModel
import dev.restudio.data.api.DataAdapter
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.EditTarget
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.RowEdit
import dev.restudio.data.jdbc.SqlKeywords
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.TlsMode
import dev.restudio.data.model.TlsSupport
import java.net.InetSocketAddress
import java.time.Duration

/**
 * Connects to Cassandra (or ScyllaDB) with the Apache Cassandra Java driver. The database field is the default keyspace.
 * The host field takes one contact point or a comma-separated list. The driver finds the local datacenter from the
 * contact points, so the connection needs no datacenter name.
 */
class CassandraAdapter : DataAdapter {
  override fun connect(config: ConnectionConfig, password: String?): DataSession {
    val loader = CassandraAdapter::class.java.classLoader
    val thread = Thread.currentThread()
    val previous = thread.contextClassLoader
    // The driver reads its reference.conf through the context class loader. The IDE thread has another one.
    thread.contextClassLoader = loader
    try {
      val options = DriverConfigLoader.programmaticBuilder()
        .withClass(DefaultDriverOption.LOAD_BALANCING_POLICY_CLASS, DcInferringLoadBalancingPolicy::class.java)
        .withDuration(DefaultDriverOption.CONNECTION_INIT_QUERY_TIMEOUT, Duration.ofSeconds(10))
        .withDuration(DefaultDriverOption.REQUEST_TIMEOUT, Duration.ofSeconds(30))
        .withDuration(DefaultDriverOption.METADATA_SCHEMA_REQUEST_TIMEOUT, Duration.ofSeconds(30))
        .build()
      val builder = CqlSession.builder()
        .withClassLoader(loader)
        .withConfigLoader(options)
        // More contact points let the driver start when one node is down. It finds the other nodes itself.
        .addContactPoints(config.endpoints().map { (host, port) -> InetSocketAddress(host, port) })
      if (config.user.isNotEmpty()) builder.withAuthCredentials(config.user, password.orEmpty())
      if (config.database.isNotEmpty()) builder.withKeyspace(CqlIdentifier.fromInternal(config.database))
      if (config.tlsMode != TlsMode.DISABLE) {
        builder.withSslEngineFactory(ProgrammaticSslEngineFactory(TlsSupport.sslContext(config.tlsMode, config.tlsCaFile), null, config.tlsMode == TlsMode.VERIFY))
      }
      return CassandraSession(builder.build())
    }
    finally {
      thread.contextClassLoader = previous
    }
  }
}

/**
 * The tree shows the keyspaces, their tables and the columns with their key role. The console runs CQL. A
 * `SELECT ... FROM <one table>` result with all primary key columns can change.
 */
class CassandraSession(private val session: CqlSession) : DataSession {
  override val consoleExtension: String = "sql"

  private val codecs: CodecRegistry get() = session.context.codecRegistry

  override fun children(parent: DataNode?): List<DataNode> = when (parent?.kind) {
    null -> session.metadata.keyspaces.keys.map { it.asInternal() }
      .sortedWith(compareBy({ it in SYSTEM_KEYSPACES }, { it }))
      .map { DataNode(NodeKind.SCHEMA, it, mapOf(KEYSPACE to it)) }
    NodeKind.SCHEMA -> {
      val keyspace = session.metadata.getKeyspace(CqlIdentifier.fromInternal(parent.path.getValue(KEYSPACE))).orElse(null)
      keyspace?.tables?.keys?.map { it.asInternal() }?.sorted()?.map { DataNode(NodeKind.TABLE, it, parent.path + (TABLE to it)) }.orEmpty()
    }
    NodeKind.TABLE -> {
      val table = table(parent.path.getValue(KEYSPACE), parent.path.getValue(TABLE)) ?: return emptyList()
      val partition = table.partitionKey.map { it.name }.toSet()
      val clustering = table.clusteringColumns.keys.map { it.name }.toSet()
      table.columns.values.map { column ->
        val role = when (column.name) {
          in partition -> " " + DataBundle.message("cassandra.partition.key")
          in clustering -> " " + DataBundle.message("cassandra.clustering")
          else -> ""
        }
        val kind = if (column.name in partition || column.name in clustering) NodeKind.KEY else NodeKind.COLUMN
        DataNode(kind, column.name.asInternal(), parent.path, column.type.asCql(false, true) + role, leaf = true)
      }
    }
    else -> emptyList()
  }

  private fun table(keyspace: String, name: String): TableMetadata? =
    session.metadata.getKeyspace(CqlIdentifier.fromInternal(keyspace)).flatMap { it.getTable(CqlIdentifier.fromInternal(name)) }.orElse(null)

  override fun previewQuery(node: DataNode): String? {
    if (node.kind != NodeKind.TABLE) return null
    val keyspace = CqlIdentifier.fromInternal(node.path.getValue(KEYSPACE)).asCql(true)
    val table = CqlIdentifier.fromInternal(node.path.getValue(TABLE)).asCql(true)
    return "SELECT * FROM $keyspace.$table LIMIT $PREVIEW;"
  }

  override fun execute(text: String): QueryResult {
    val start = System.nanoTime()
    val result = session.execute(SimpleStatement.newInstance(text.trim().removeSuffix(";")).setPageSize(MAX_ROWS))
    val definitions = result.columnDefinitions
    val millis = { (System.nanoTime() - start) / 1_000_000 }
    // A conditional write (IF ...) gives an "[applied]" row; it is a write result, not data.
    val conditional = definitions.contains("[applied]") && !text.trimStart().startsWith("select", ignoreCase = true)
    if (definitions.size() == 0 || conditional) {
      return QueryResult.Message(if (result.wasApplied()) DataBundle.message("cassandra.done") else DataBundle.message("cassandra.not.applied"), millis())
    }
    val columns = definitions.map { it.name.asInternal() }
    val rows = mutableListOf<List<String?>>()
    val iterator = result.iterator()
    while (rows.size < MAX_ROWS && iterator.hasNext()) {
      val row = iterator.next()
      rows += columns.indices.map { i -> row.getObject(i)?.let { show(it) } }
    }
    val more = iterator.hasNext()
    return QueryResult.Table(columns, rows, more, millis(), runCatching { editTarget(text, columns) }.getOrNull())
  }

  private fun show(value: Any): String = value.toString()

  private fun editTarget(text: String, columns: List<String>): EditTarget? {
    val match = SINGLE_TABLE_SELECT.matchEntire(text.trim().removeSuffix(";").trim()) ?: return null
    val parts = match.groupValues[1].split('.').map { if (it.startsWith("\"")) it.removeSurrounding("\"") else it.lowercase() }
    val keyspace = parts.getOrNull(parts.size - 2) ?: session.keyspace.map { it.asInternal() }.orElse(null) ?: return null
    val table = table(keyspace, parts.last()) ?: return null
    val keys = (table.partitionKey + table.clusteringColumns.keys).map { it.name.asInternal() }
    if (!columns.containsAll(keys)) return null
    val editable = columns.filter { it !in keys && table.getColumn(CqlIdentifier.fromInternal(it)).isPresent }.toSet()
    return EditTarget(keys, editable, mapOf(KEYSPACE to keyspace, TABLE to table.name.asInternal()))
  }

  /**
   * Writes each edit with a prepared `UPDATE` or `DELETE` by the full primary key. The cell text goes through the codec of
   * the column type, so a number stays a number. Cassandra has no transaction across rows.
   */
  override fun applyEdits(target: EditTarget, edits: List<RowEdit>): Int {
    val table = table(target.handle.getValue(KEYSPACE), target.handle.getValue(TABLE)) ?: error("The table does not exist")
    val name = "${table.keyspace.asCql(true)}.${table.name.asCql(true)}"
    for (edit in edits) {
      val where = edit.key.keys.joinToString(" AND ") { "${CqlIdentifier.fromInternal(it).asCql(true)} = ?" }
      val (cql, values) = when (edit) {
        is RowEdit.Update -> "UPDATE $name SET ${edit.changes.keys.joinToString(", ") { "${CqlIdentifier.fromInternal(it).asCql(true)} = ?" }} WHERE $where" to
          (edit.changes.entries + edit.key.entries).map { (column, text) -> value(table, column, text) }
        is RowEdit.Delete -> "DELETE FROM $name WHERE $where" to edit.key.entries.map { (column, text) -> value(table, column, text) }
        is RowEdit.Insert -> throw UnsupportedOperationException()
      }
      session.execute(session.prepare(cql).bind(*values.toTypedArray()))
    }
    return edits.size
  }

  private fun value(table: TableMetadata, column: String, text: String?): Any? {
    if (text == null) return null
    val type = table.getColumn(CqlIdentifier.fromInternal(column)).orElseThrow().type
    return codecs.codecFor<Any>(type).parse(literal(type, text))
  }

  /** The CQL literal of a cell text: the text types, the times and the addresses need quotes. */
  private fun literal(type: DataType, text: String): String =
    if (type in QUOTED) "'" + text.replace("'", "''") + "'" else text

  override fun completionModel(): CompletionModel {
    val tables = session.metadata.keyspaces.values.filter { it.name.asInternal() !in SYSTEM_KEYSPACES }.flatMap { keyspace ->
      keyspace.tables.values.map { table ->
        CompletionModel.TableInfo(keyspace.name.asInternal(), table.name.asInternal(), table.columns.keys.map { it.asInternal() })
      }
    }
    return CompletionModel(tables, SqlKeywords.ALL + CQL_KEYWORDS)
  }

  override fun close() {
    session.close()
  }

  companion object {
    private const val MAX_ROWS = 500
    private const val PREVIEW = 100
    private const val KEYSPACE = "keyspace"
    private const val TABLE = "table"
    private val SYSTEM_KEYSPACES = setOf("system", "system_auth", "system_schema", "system_distributed", "system_traces", "system_views", "system_virtual_schema")
    private val QUOTED = setOf(DataTypes.TEXT, DataTypes.ASCII, DataTypes.TIMESTAMP, DataTypes.DATE, DataTypes.TIME, DataTypes.INET)
    private val CQL_KEYWORDS = listOf("KEYSPACE", "KEYSPACES", "ALLOW", "FILTERING", "TTL", "WRITETIME", "IF", "APPLIED", "USING", "TOKEN", "BATCH", "APPLY", "DESCRIBE")
    private val SINGLE_TABLE_SELECT = Regex("""(?is)select\s+.+?\s+from\s+((?:[\w"]+\.)?[\w"]+)(?:\s+(?:where|limit|allow|per)\b.*)?""")
  }
}
