package dev.restudio.data.schema

import dev.restudio.data.api.DataSession
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.ssh.TunneledSession

/**
 * One column of a table definition. [type] is the type text of the database, for example `varchar(40)`. [default] is
 * the SQL expression of the default value, as the database gives it, or null for no default.
 */
data class ColumnDef(
  val name: String,
  val type: String,
  val nullable: Boolean = true,
  val default: String? = null,
  val primaryKey: Boolean = false,
  val autoIncrement: Boolean = false,
  val comment: String? = null,
)

/** A foreign key: [columns] point to [refColumns] of the table [refTable]. [onDelete] is a rule such as `CASCADE`. */
data class ForeignKeyDef(
  val name: String?,
  val columns: List<String>,
  val refSchema: String?,
  val refTable: String,
  val refColumns: List<String>,
  val onDelete: String? = null,
)

data class IndexDef(val name: String, val columns: List<String>, val unique: Boolean = false)

/**
 * The definition of one table. [schema] is the qualifier of the table name: the schema, or the database in MySQL. A
 * null schema gives a name without a qualifier. [primaryKeyName] is the constraint name of the primary key, when the
 * database gave one. An ALTER that changes the primary key needs it.
 */
data class TableDef(
  val name: String,
  val schema: String? = null,
  val columns: List<ColumnDef> = emptyList(),
  val foreignKeys: List<ForeignKeyDef> = emptyList(),
  val indexes: List<IndexDef> = emptyList(),
  val comment: String? = null,
  val primaryKeyName: String? = null,
) {
  val primaryKey: List<String> get() = columns.filter { it.primaryKey }.map { it.name }

  fun column(name: String): ColumnDef? = columns.firstOrNull { it.name == name }
}

/** The SQL statements of a change and the parts of the change that the database cannot do. */
data class DdlScript(val statements: List<String>, val warnings: List<String> = emptyList()) {
  /** The statements with a `;` after each one, and the warnings as SQL comments first. */
  fun text(): String = buildString {
    warnings.forEach { append("-- ").append(it).append('\n') }
    if (warnings.isNotEmpty() && statements.isNotEmpty()) append('\n')
    statements.forEach { append(it).append(";\n") }
  }
}

/** The JDBC session of this session, also through an SSH tunnel, or null for a source without SQL. */
fun DataSession.jdbc(): JdbcSession? = when (this) {
  is JdbcSession -> this
  is TunneledSession -> delegate.jdbc()
  else -> null
}
