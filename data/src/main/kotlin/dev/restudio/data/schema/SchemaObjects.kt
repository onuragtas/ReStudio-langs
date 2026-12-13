package dev.restudio.data.schema

import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.JdbcSession

/**
 * The schema objects besides the tables and the views: indexes, triggers, sequences, routines, PostgreSQL extensions
 * and partitions. They show in the tree, and they give their DDL.
 *
 * A folder of these objects has the path key [JdbcSession.TYPE] with one of [TYPES]. An object node has the kind
 * [NodeKind.OTHER] and the keys [OBJECT_TYPE] and [OBJECT].
 */
object SchemaObjects {
  const val INDEX = "INDEX"
  const val TRIGGER = "TRIGGER"
  const val SEQUENCE = "SEQUENCE"
  const val ROUTINE = "ROUTINE"
  const val EXTENSION = "EXTENSION"
  const val PARTITION = "PARTITION"
  val TYPES = setOf(INDEX, TRIGGER, SEQUENCE, ROUTINE, EXTENSION, PARTITION)

  /** The path key of the object type of an object node: one of [TYPES]. */
  const val OBJECT_TYPE = "objectType"

  /** The path key of the object name. */
  const val OBJECT = "object"

  /** The path key of the table of an index, a trigger or a partition. */
  const val OWNER_TABLE = "ownerTable"

  /** The path key of the routine kind, for example `FUNCTION` or `PROCEDURE`. */
  const val ROUTINE_KIND = "routineKind"

  /** The path key of the PostgreSQL routine arguments, for the DROP statement. */
  const val ARGUMENTS = "arguments"

  /** The path key of the PostgreSQL object id of a routine or a trigger. */
  const val OID = "oid"

  /**
   * The path key of a folder below a table: one of [TABLE_FOLDERS]. The folder path is the table path with this key,
   * so the folder keeps the [JdbcSession.TYPE] of the table.
   */
  const val TABLE_FOLDER = "tableFolder"
  const val COLUMNS = "COLUMNS"
  const val KEYS = "KEYS"
  const val FOREIGN_KEYS = "FOREIGN_KEYS"

  /** The folders below a table, in the order of the tree. A view has only the columns. */
  val TABLE_FOLDERS = listOf(COLUMNS, KEYS, FOREIGN_KEYS, INDEX, TRIGGER)

  /** The object type of a primary key in the keys folder. A unique key has the type [INDEX]. */
  const val PRIMARY_KEY = "PRIMARY_KEY"

  /** The object type of a foreign key in the foreign keys folder. */
  const val FOREIGN_KEY = "FOREIGN_KEY"

  /** At most this many objects show in one folder. */
  private const val MAX_OBJECTS = 2000
  private val SYSTEM_SCHEMAS = setOf("pg_catalog", "information_schema", "INFORMATION_SCHEMA", "performance_schema", "sys", "mysql")

  /** The object folders of a schema or a database with [path], after the tables and the views. */
  fun folders(dialect: JdbcDialect, path: Map<String, String>): List<DataNode> {
    // The system schemas have thousands of routines and indexes. They are noise in the tree and in the search.
    if ((path[JdbcSession.SCHEMA] ?: path[JdbcSession.CATALOG]) in SYSTEM_SCHEMAS) return emptyList()
    val types = when (dialect) {
      JdbcDialect.POSTGRESQL, JdbcDialect.ORACLE, JdbcDialect.SQLSERVER -> listOf(INDEX, TRIGGER, SEQUENCE, ROUTINE)
      JdbcDialect.MYSQL -> listOf(INDEX, TRIGGER, ROUTINE)
      JdbcDialect.SQLITE -> listOf(INDEX, TRIGGER)
    }
    return types.map { folder(it, path) }
  }

  /** The folders at the top of a connection, after the schemas. PostgreSQL has its extensions there. */
  fun topFolders(dialect: JdbcDialect): List<DataNode> =
    if (dialect == JdbcDialect.POSTGRESQL) listOf(folder(EXTENSION, emptyMap())) else emptyList()

  private fun folder(type: String, path: Map<String, String>) =
    DataNode(NodeKind.FOLDER, DataBundle.message(if (type == INDEX) "node.indexes" else "node." + type.lowercase() + "s"), path + (JdbcSession.TYPE to type))

  fun isObjectFolder(node: DataNode): Boolean = node.kind == NodeKind.FOLDER && node.path[JdbcSession.TYPE] in TYPES

  /** True when [node] is a folder below a table: its columns, keys, foreign keys, indexes or triggers. */
  fun isTableFolder(node: DataNode): Boolean = node.kind == NodeKind.FOLDER && node.path[TABLE_FOLDER] != null

  /** True when [node] is the columns folder of a table or a view. */
  fun isColumnsFolder(node: DataNode): Boolean = node.kind == NodeKind.FOLDER && node.path[TABLE_FOLDER] == COLUMNS

  /**
   * The rows below a table or a view, like DataGrip: one folder for the columns, the keys, the foreign keys, the
   * indexes and the triggers. A view has only the columns folder. The partitions of a table come after the folders.
   */
  fun tableFolders(session: JdbcSession, table: DataNode): List<DataNode> {
    val types = if (table.kind == NodeKind.TABLE) TABLE_FOLDERS else listOf(COLUMNS)
    return types.map { DataNode(NodeKind.FOLDER, DataBundle.message(tableFolderKey(it)), table.path + (TABLE_FOLDER to it)) } + tableExtras(session, table)
  }

  private fun tableFolderKey(type: String): String = when (type) {
    COLUMNS -> "node.columns"
    KEYS -> "node.keys"
    FOREIGN_KEYS -> "node.foreign.keys"
    INDEX -> "node.indexes"
    else -> "node.triggers"
  }

  /** The rows of a folder below a table. A column has the path of its table, as before the folders. */
  fun tableFolderChildren(session: JdbcSession, folder: DataNode): List<DataNode> {
    val table = folder.path - TABLE_FOLDER
    val name = table[JdbcSession.TABLE] ?: return emptyList()
    return when (val type = folder.path.getValue(TABLE_FOLDER)) {
      COLUMNS -> session.columns(DataNode(NodeKind.TABLE, name, table))
      KEYS, FOREIGN_KEYS -> keys(session, table, name, type == FOREIGN_KEYS)
      INDEX, TRIGGER -> list(session, DataNode(NodeKind.FOLDER, "", table - JdbcSession.TABLE + (JdbcSession.TYPE to type)), ownerTable = name)
      else -> emptyList()
    }
  }

  /** The primary key and the unique keys of a table, or its foreign keys with [foreign]. */
  private fun keys(session: JdbcSession, table: Map<String, String>, name: String, foreign: Boolean): List<DataNode> {
    val def = SchemaReader(session).table(table)
    val base = table - JdbcSession.TABLE - JdbcSession.TYPE
    fun node(type: String, objectName: String, detail: String) =
      DataNode(NodeKind.OTHER, objectName, base + mapOf(OBJECT_TYPE to type, OBJECT to objectName, OWNER_TABLE to name), detail, leaf = true)
    if (foreign) {
      return def.foreignKeys.map { key ->
        val keyName = key.name ?: "fk_${name}_${key.columns.joinToString("_")}"
        node(FOREIGN_KEY, keyName, DataBundle.message("node.key.foreign.detail", key.columns.joinToString(", "), key.refTable, key.refColumns.joinToString(", ")))
      }
    }
    val primary = def.primaryKey.takeIf { it.isNotEmpty() }?.let {
      node(PRIMARY_KEY, def.primaryKeyName ?: DataBundle.message("node.key.primary"), DataBundle.message("node.key.primary.detail", it.joinToString(", ")))
    }
    return listOfNotNull(primary) + def.indexes.filter { it.unique }.map {
      node(INDEX, it.name, DataBundle.message("node.key.unique.detail", it.columns.joinToString(", ")))
    }
  }

  /** A column of a table, from [DataSession.children]. The columns are in the columns folder of the table. */
  fun columns(session: DataSession, table: DataNode): List<DataNode> {
    val children = session.children(table)
    val folder = children.firstOrNull(::isColumnsFolder) ?: return children.filter { it.kind == NodeKind.COLUMN || it.kind == NodeKind.KEY }
    return session.children(folder)
  }

  /** The objects of an object folder. With [ownerTable], only the indexes or the triggers of that table. */
  fun list(session: JdbcSession, folder: DataNode, ownerTable: String? = null): List<DataNode> {
    val type = folder.path.getValue(JdbcSession.TYPE)
    val dialect = session.dialect
    val schema = SchemaReader(session).qualifier(folder.path)
    if (type == PARTITION) return partitions(session, folder)
    val sql = listSql(dialect, type) ?: return emptyList()
    val rows = rows(session, sql, if (sql.contains('?')) listOf(schema) else emptyList())
      .filter { ownerTable == null || it.getOrNull(1) == ownerTable }
    return rows.take(MAX_OBJECTS).map { row ->
      val name = row[0].orEmpty()
      val second = row.getOrNull(1)
      val path = folder.path - JdbcSession.TYPE + buildMap {
        put(OBJECT_TYPE, type)
        put(OBJECT, name)
        when (type) {
          INDEX, TRIGGER -> second?.let { put(OWNER_TABLE, it) }
          ROUTINE -> second?.let { put(ROUTINE_KIND, it.uppercase()) }
        }
        row.getOrNull(2)?.let { put(ARGUMENTS, it) }
        row.getOrNull(3)?.let { put(OID, it) }
      }
      val detail = when (type) {
        INDEX, TRIGGER -> second?.let { DataBundle.message("node.object.on", it) }
        ROUTINE -> listOfNotNull(row.getOrNull(2)?.let { "($it)" }, second?.lowercase()).joinToString(" ").ifEmpty { null }
        EXTENSION -> second
        else -> null
      }
      DataNode(NodeKind.OTHER, name, path, detail, leaf = true)
    }
  }

  private fun listSql(dialect: JdbcDialect, type: String): String? = when (dialect) {
    JdbcDialect.POSTGRESQL -> when (type) {
      INDEX -> "SELECT indexname, tablename FROM pg_indexes WHERE schemaname = ? ORDER BY indexname"
      TRIGGER -> "SELECT t.tgname, c.relname, NULL, t.oid::text FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid " +
                 "JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = ? AND NOT t.tgisinternal ORDER BY t.tgname"
      SEQUENCE -> "SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = ? AND c.relkind = 'S' ORDER BY c.relname"
      ROUTINE -> "SELECT p.proname, CASE p.prokind WHEN 'p' THEN 'procedure' ELSE 'function' END, pg_get_function_identity_arguments(p.oid), p.oid::text " +
                 "FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace WHERE n.nspname = ? AND p.prokind IN ('f', 'p') ORDER BY p.proname"
      EXTENSION -> "SELECT extname, extversion FROM pg_extension ORDER BY extname"
      else -> null
    }
    JdbcDialect.MYSQL -> when (type) {
      INDEX -> "SELECT DISTINCT INDEX_NAME, TABLE_NAME FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = ? ORDER BY TABLE_NAME, INDEX_NAME"
      TRIGGER -> "SELECT TRIGGER_NAME, EVENT_OBJECT_TABLE FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA = ? ORDER BY TRIGGER_NAME"
      ROUTINE -> "SELECT ROUTINE_NAME, ROUTINE_TYPE FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA = ? ORDER BY ROUTINE_NAME"
      else -> null
    }
    JdbcDialect.SQLITE -> when (type) {
      INDEX -> "SELECT name, tbl_name FROM sqlite_master WHERE type = 'index' AND sql IS NOT NULL ORDER BY name"
      TRIGGER -> "SELECT name, tbl_name FROM sqlite_master WHERE type = 'trigger' ORDER BY name"
      else -> null
    }
    JdbcDialect.ORACLE -> when (type) {
      INDEX -> "SELECT index_name, table_name FROM all_indexes WHERE owner = ? ORDER BY index_name"
      TRIGGER -> "SELECT trigger_name, table_name FROM all_triggers WHERE owner = ? ORDER BY trigger_name"
      SEQUENCE -> "SELECT sequence_name FROM all_sequences WHERE sequence_owner = ? ORDER BY sequence_name"
      ROUTINE -> "SELECT object_name, object_type FROM all_objects WHERE owner = ? AND object_type IN ('FUNCTION', 'PROCEDURE', 'PACKAGE') ORDER BY object_name"
      else -> null
    }
    JdbcDialect.SQLSERVER -> when (type) {
      INDEX -> "SELECT i.name, t.name FROM sys.indexes i JOIN sys.tables t ON t.object_id = i.object_id WHERE SCHEMA_NAME(t.schema_id) = ? " +
               "AND i.name IS NOT NULL ORDER BY i.name"
      TRIGGER -> "SELECT tr.name, OBJECT_NAME(tr.parent_id) FROM sys.triggers tr JOIN sys.objects o ON o.object_id = tr.object_id " +
                 "WHERE SCHEMA_NAME(o.schema_id) = ? ORDER BY tr.name"
      SEQUENCE -> "SELECT name FROM sys.sequences WHERE SCHEMA_NAME(schema_id) = ? ORDER BY name"
      ROUTINE -> "SELECT name, CASE WHEN type = 'P' THEN 'procedure' ELSE 'function' END FROM sys.objects " +
                 "WHERE type IN ('P', 'FN', 'IF', 'TF') AND SCHEMA_NAME(schema_id) = ? ORDER BY name"
      else -> null
    }
  }

  /**
   * The extra rows below a table, after its columns. A partitioned table of PostgreSQL gets a folder of its
   * partitions. A partitioned table of MySQL gets one row for each partition.
   */
  fun tableExtras(session: JdbcSession, table: DataNode): List<DataNode> {
    if (table.kind != NodeKind.TABLE) return emptyList()
    val name = table.path[JdbcSession.TABLE] ?: return emptyList()
    val schema = SchemaReader(session).qualifier(table.path)
    return runCatching {
      when (session.dialect) {
        JdbcDialect.POSTGRESQL -> {
          val kind = rows(session, "SELECT c.relkind::text FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = ? AND c.relname = ?",
                          listOf(schema, name)).firstOrNull()?.firstOrNull()
          if (kind == "p") listOf(folder(PARTITION, table.path)) else emptyList()
        }
        JdbcDialect.MYSQL -> partitions(session, DataNode(NodeKind.FOLDER, "", table.path + (JdbcSession.TYPE to PARTITION)))
        else -> emptyList()
      }
    }.getOrDefault(emptyList())
  }

  /** The partitions of the table of [folder]. A PostgreSQL partition is a table, so it opens in the data editor. */
  private fun partitions(session: JdbcSession, folder: DataNode): List<DataNode> {
    val table = folder.path.getValue(JdbcSession.TABLE)
    val schema = SchemaReader(session).qualifier(folder.path)
    return when (session.dialect) {
      JdbcDialect.POSTGRESQL -> rows(
        session,
        "SELECT c.relname, pg_get_expr(c.relpartbound, c.oid) FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid " +
        "JOIN pg_class p ON p.oid = i.inhparent JOIN pg_namespace n ON n.oid = p.relnamespace WHERE n.nspname = ? AND p.relname = ? ORDER BY c.relname",
        listOf(schema, table),
      ).map { row ->
        val path = folder.path - JdbcSession.TYPE + mapOf(JdbcSession.TYPE to "TABLE", JdbcSession.TABLE to row[0].orEmpty())
        DataNode(NodeKind.TABLE, row[0].orEmpty(), path, row.getOrNull(1))
      }
      JdbcDialect.MYSQL -> rows(
        session,
        "SELECT PARTITION_NAME, PARTITION_METHOD, PARTITION_DESCRIPTION, TABLE_ROWS FROM information_schema.PARTITIONS " +
        "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND PARTITION_NAME IS NOT NULL ORDER BY PARTITION_ORDINAL_POSITION",
        listOf(schema, table),
      ).map { row ->
        val detail = DataBundle.message("node.partition.detail", listOfNotNull(row[1], row[2]).joinToString(" "), row.getOrNull(3) ?: "?")
        DataNode(NodeKind.OTHER, row[0].orEmpty(), folder.path - JdbcSession.TYPE + mapOf(OBJECT_TYPE to PARTITION, OBJECT to row[0].orEmpty(),
                                                                                         OWNER_TABLE to table), detail, leaf = true)
      }
      else -> emptyList()
    }
  }

  /** The rows of [sql] with the text parameters [parameters]. */
  fun rows(session: JdbcSession, sql: String, parameters: List<String?> = emptyList()): List<List<String?>> =
    session.connection.prepareStatement(sql).use { statement ->
      parameters.forEachIndexed { i, value -> statement.setString(i + 1, value) }
      statement.executeQuery().use { rows ->
        val count = rows.metaData.columnCount
        buildList { while (rows.next()) add((1..count).map { rows.getString(it) }) }
      }
    }
}
