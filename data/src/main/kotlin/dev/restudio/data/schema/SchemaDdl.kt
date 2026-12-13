package dev.restudio.data.schema

import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.schema.SchemaObjects.rows

/**
 * Gives the DDL of a tree node and the DROP statement of a node.
 *
 * Each database gives the DDL in its own way: PostgreSQL through the `pg_get_*def` functions, MySQL through
 * `SHOW CREATE`, SQLite through `sqlite_master`, Oracle through `DBMS_METADATA` and SQL Server through
 * `OBJECT_DEFINITION`. A table of PostgreSQL and SQL Server has no such function, so its DDL comes from the metadata.
 */
class SchemaDdl(private val session: JdbcSession) {
  private val dialect = session.dialect
  private val reader = SchemaReader(session)
  private val generator = DdlGenerator(dialect)

  /** True when [node] has DDL: a table, a view, or an object of [SchemaObjects]. */
  fun hasDdl(node: DataNode): Boolean = node.kind == NodeKind.TABLE || node.kind == NodeKind.VIEW || objectType(node) != null

  private fun objectType(node: DataNode): String? = node.path[SchemaObjects.OBJECT_TYPE]?.takeIf { node.kind == NodeKind.OTHER }

  /** The DDL text of [node], with a `;` after each statement. */
  fun ddl(node: DataNode): String {
    val schema = reader.qualifier(node.path)
    val text = when {
      node.kind == NodeKind.TABLE -> tableDdl(node, schema)
      node.kind == NodeKind.VIEW -> viewDdl(node.path.getValue(JdbcSession.TABLE), schema)
      else -> objectDdl(node, schema)
    }
    return text.trim().let { if (it.endsWith(";") || it.endsWith("/")) it else "$it;" } + "\n"
  }

  private fun tableDdl(node: DataNode, schema: String?): String {
    val name = node.path.getValue(JdbcSession.TABLE)
    return when (dialect) {
      JdbcDialect.MYSQL -> first("SHOW CREATE TABLE ${generator.qualified(schema, name)}", 2)
      JdbcDialect.SQLITE -> rows(session, "SELECT sql FROM sqlite_master WHERE tbl_name = ? AND sql IS NOT NULL ORDER BY type = 'table' DESC, name", listOf(name))
        .joinToString(";\n\n") { it[0].orEmpty() }
      JdbcDialect.ORACLE -> metadata("TABLE", name, schema)
      JdbcDialect.POSTGRESQL, JdbcDialect.SQLSERVER -> generator.createTable(reader.table(node.path)).text()
    }
  }

  private fun viewDdl(name: String, schema: String?): String = when (dialect) {
    JdbcDialect.POSTGRESQL -> {
      val row = rows(session, "SELECT c.relkind::text, pg_get_viewdef(c.oid, true) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace " +
                              "WHERE n.nspname = ? AND c.relname = ?", listOf(schema, name)).firstOrNull() ?: notFound(name)
      val kind = if (row[0] == "m") "MATERIALIZED VIEW" else "OR REPLACE VIEW"
      "CREATE $kind ${generator.qualified(schema, name)} AS\n${row[1].orEmpty().trim()}"
    }
    JdbcDialect.MYSQL -> first("SHOW CREATE VIEW ${generator.qualified(schema, name)}", 2)
    JdbcDialect.SQLITE -> rows(session, "SELECT sql FROM sqlite_master WHERE type = 'view' AND name = ?", listOf(name)).firstOrNull()?.get(0) ?: notFound(name)
    JdbcDialect.ORACLE -> metadata("VIEW", name, schema)
    JdbcDialect.SQLSERVER -> definition(schema, name)
  }

  private fun objectDdl(node: DataNode, schema: String?): String {
    val type = objectType(node) ?: notFound(node.name)
    val name = node.path[SchemaObjects.OBJECT] ?: node.name
    val table = node.path[SchemaObjects.OWNER_TABLE]
    if (type == SchemaObjects.PRIMARY_KEY || type == SchemaObjects.FOREIGN_KEY) return keyDdl(node, type, name, table.orEmpty())
    return when (dialect) {
      JdbcDialect.POSTGRESQL -> when (type) {
        SchemaObjects.INDEX -> firstOf("SELECT indexdef FROM pg_indexes WHERE schemaname = ? AND indexname = ?", schema, name)
        SchemaObjects.TRIGGER -> firstOf("SELECT pg_get_triggerdef(?::oid, true)", node.path[SchemaObjects.OID])
        SchemaObjects.ROUTINE -> firstOf("SELECT pg_get_functiondef(?::oid)", node.path[SchemaObjects.OID])
        SchemaObjects.SEQUENCE -> {
          val row = rows(session, "SELECT start_value::text, increment_by::text, min_value::text, max_value::text, cache_size::text, cycle::text " +
                                  "FROM pg_sequences WHERE schemaname = ? AND sequencename = ?", listOf(schema, name)).firstOrNull() ?: notFound(name)
          "CREATE SEQUENCE ${generator.qualified(schema, name)} START WITH ${row[0]} INCREMENT BY ${row[1]} MINVALUE ${row[2]} MAXVALUE ${row[3]} " +
          "CACHE ${row[4]}${if (row[5] == "true") " CYCLE" else ""}"
        }
        SchemaObjects.EXTENSION -> "CREATE EXTENSION IF NOT EXISTS ${generator.quote(name)}" + (node.detail?.let { " VERSION ${generator.literal(it)}" } ?: "")
        else -> notFound(name)
      }
      JdbcDialect.MYSQL -> when (type) {
        SchemaObjects.INDEX -> mysqlIndex(schema, table.orEmpty(), name)
        SchemaObjects.TRIGGER -> first("SHOW CREATE TRIGGER ${generator.qualified(schema, name)}", 3)
        SchemaObjects.ROUTINE -> first("SHOW CREATE ${node.path[SchemaObjects.ROUTINE_KIND] ?: "PROCEDURE"} ${generator.qualified(schema, name)}", 3)
        SchemaObjects.PARTITION -> first("SHOW CREATE TABLE ${generator.qualified(schema, table.orEmpty())}", 2)
        else -> notFound(name)
      }
      JdbcDialect.SQLITE -> rows(session, "SELECT sql FROM sqlite_master WHERE name = ?", listOf(name)).firstOrNull()?.get(0) ?: notFound(name)
      JdbcDialect.ORACLE -> metadata(if (type == SchemaObjects.ROUTINE) node.path[SchemaObjects.ROUTINE_KIND] ?: "PROCEDURE" else type, name, schema)
      JdbcDialect.SQLSERVER -> when (type) {
        SchemaObjects.INDEX -> sqlServerIndex(node, table.orEmpty(), name)
        SchemaObjects.SEQUENCE -> {
          val row = rows(session, "SELECT CAST(start_value AS varchar(40)), CAST(increment AS varchar(40)), TYPE_NAME(user_type_id) FROM sys.sequences " +
                                  "WHERE SCHEMA_NAME(schema_id) = ? AND name = ?", listOf(schema, name)).firstOrNull() ?: notFound(name)
          "CREATE SEQUENCE ${generator.qualified(schema, name)} AS ${row[2]} START WITH ${row[0]} INCREMENT BY ${row[1]}"
        }
        else -> definition(schema, name)
      }
    }
  }

  /** The ALTER TABLE statement that adds the primary key or the foreign key [name] of [table]. */
  private fun keyDdl(node: DataNode, type: String, name: String, table: String): String {
    // SQLite has no ALTER TABLE for the keys. They are in the CREATE TABLE statement.
    if (dialect == JdbcDialect.SQLITE) {
      return rows(session, "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = ?", listOf(table)).firstOrNull()?.get(0) ?: notFound(table)
    }
    val def = reader.table(node.path + (JdbcSession.TABLE to table))
    if (type == SchemaObjects.PRIMARY_KEY) return generator.addPrimaryKey(def)
    val key = def.foreignKeys.firstOrNull { it.name == name } ?: notFound(name)
    return generator.addForeignKey(def, key)
  }

  private fun mysqlIndex(schema: String?, table: String, name: String): String {
    val rows = rows(session, "SELECT COLUMN_NAME, NON_UNIQUE FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND INDEX_NAME = ? " +
                             "ORDER BY SEQ_IN_INDEX", listOf(schema, table, name))
    if (rows.isEmpty()) notFound(name)
    if (name == "PRIMARY") return "ALTER TABLE ${generator.qualified(schema, table)} ADD PRIMARY KEY (${rows.joinToString(", ") { generator.quote(it[0].orEmpty()) }})"
    return generator.createIndex(TableDef(table, schema), IndexDef(name, rows.map { it[0].orEmpty() }, rows.first()[1] == "0"))
  }

  private fun sqlServerIndex(node: DataNode, table: String, name: String): String {
    val def = reader.table(node.path + (JdbcSession.TABLE to table))
    val index = def.indexes.firstOrNull { it.name == name }
    if (index != null) return generator.createIndex(def, index)
    if (def.primaryKeyName == name) return "ALTER TABLE ${generator.qualified(def)} ADD CONSTRAINT ${generator.quote(name)} PRIMARY KEY (${def.primaryKey.joinToString(", ") { generator.quote(it) }})"
    notFound(name)
  }

  private fun metadata(type: String, name: String, schema: String?): String =
    firstOf("SELECT DBMS_METADATA.GET_DDL(?, ?, ?) FROM DUAL", type.replace(' ', '_'), name, schema)

  private fun definition(schema: String?, name: String): String =
    firstOf("SELECT OBJECT_DEFINITION(OBJECT_ID(?))", generator.qualified(schema, name))

  private fun firstOf(sql: String, vararg parameters: String?): String =
    rows(session, sql, parameters.toList()).firstOrNull()?.firstOrNull() ?: notFound(parameters.filterNotNull().lastOrNull().orEmpty())

  /** The cell [column] of the first row of a statement without parameters, for the `SHOW CREATE` statements. */
  private fun first(sql: String, column: Int): String = session.connection.createStatement().use { statement ->
    statement.executeQuery(sql).use { rows -> if (rows.next()) rows.getString(column) else null }
  } ?: notFound(sql)

  private fun notFound(name: String): Nothing = error(DataBundle.message("schema.ddl.missing", name))

  /** The DROP statement of [node], or null when the node cannot be dropped. */
  fun dropSql(node: DataNode): String? {
    val schema = reader.qualifier(node.path)
    val q = { name: String -> generator.qualified(schema, name) }
    if (node.kind == NodeKind.TABLE || node.kind == NodeKind.VIEW) {
      val name = node.path[JdbcSession.TABLE] ?: return null
      val view = node.kind == NodeKind.VIEW
      val materialized = view && dialect == JdbcDialect.POSTGRESQL &&
                         rows(session, "SELECT 1 FROM pg_matviews WHERE schemaname = ? AND matviewname = ?", listOf(schema, name)).isNotEmpty()
      return if (materialized) "DROP MATERIALIZED VIEW ${q(name)}" else generator.dropTable(schema, name, view)
    }
    val type = objectType(node) ?: return null
    val name = node.path[SchemaObjects.OBJECT] ?: return null
    val table = node.path[SchemaObjects.OWNER_TABLE].orEmpty()
    return when (type) {
      SchemaObjects.INDEX -> if (dialect == JdbcDialect.MYSQL && name == "PRIMARY") null else generator.dropIndex(TableDef(table, schema), name)
      SchemaObjects.PRIMARY_KEY -> when (dialect) {
        JdbcDialect.SQLITE -> null
        JdbcDialect.MYSQL -> "ALTER TABLE ${q(table)} DROP PRIMARY KEY"
        else -> "ALTER TABLE ${q(table)} DROP CONSTRAINT ${generator.quote(name)}"
      }
      SchemaObjects.FOREIGN_KEY -> when (dialect) {
        JdbcDialect.SQLITE -> null
        JdbcDialect.MYSQL -> "ALTER TABLE ${q(table)} DROP FOREIGN KEY ${generator.quote(name)}"
        else -> "ALTER TABLE ${q(table)} DROP CONSTRAINT ${generator.quote(name)}"
      }
      SchemaObjects.TRIGGER -> when (dialect) {
        JdbcDialect.POSTGRESQL -> "DROP TRIGGER ${generator.quote(name)} ON ${q(table)}"
        JdbcDialect.SQLITE -> "DROP TRIGGER ${generator.quote(name)}"
        else -> "DROP TRIGGER ${q(name)}"
      }
      SchemaObjects.SEQUENCE -> "DROP SEQUENCE ${q(name)}"
      SchemaObjects.ROUTINE -> {
        val kind = node.path[SchemaObjects.ROUTINE_KIND] ?: "FUNCTION"
        if (dialect == JdbcDialect.POSTGRESQL) "DROP $kind ${q(name)}(${node.path[SchemaObjects.ARGUMENTS].orEmpty()})" else "DROP $kind ${q(name)}"
      }
      SchemaObjects.EXTENSION -> "DROP EXTENSION ${generator.quote(name)}"
      SchemaObjects.PARTITION -> if (dialect == JdbcDialect.MYSQL) "ALTER TABLE ${q(table)} DROP PARTITION ${generator.quote(name)}" else null
      else -> null
    }
  }
}
