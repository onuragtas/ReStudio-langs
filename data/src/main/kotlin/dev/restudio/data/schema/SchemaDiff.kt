package dev.restudio.data.schema

import dev.restudio.data.DataBundle

/** One difference between two schemas. [table] is the table name; [detail] says what differs. */
data class SchemaDifference(val kind: Kind, val table: String, val detail: String) {
  enum class Kind { TABLE_MISSING, TABLE_EXTRA, COLUMN_MISSING, COLUMN_EXTRA, COLUMN_CHANGED, INDEX_CHANGED, KEY_CHANGED, COMMENT_CHANGED }

  /** The text of the difference list. */
  fun text(): String = DataBundle.message("schema.diff." + kind.name.lowercase(), table, detail)
}

/**
 * Compares the tables of a source schema with the tables of a target schema, and writes the script that makes the
 * target equal to the source.
 *
 * The comparison ignores the case of the type names. A foreign key to the own schema counts as equal in both schemas,
 * so two schemas with other names can still be equal.
 */
object SchemaDiff {
  fun compare(source: List<TableDef>, target: List<TableDef>): List<SchemaDifference> {
    val result = mutableListOf<SchemaDifference>()
    val targets = target.associateBy { it.name.lowercase() }
    val sources = source.associateBy { it.name.lowercase() }
    for (table in source) {
      val other = targets[table.name.lowercase()]
      if (other == null) {
        result += SchemaDifference(SchemaDifference.Kind.TABLE_MISSING, table.name, "")
        continue
      }
      result += compareTable(table, other)
    }
    target.filter { it.name.lowercase() !in sources }.forEach { result += SchemaDifference(SchemaDifference.Kind.TABLE_EXTRA, it.name, "") }
    return result
  }

  private fun compareTable(source: TableDef, target: TableDef): List<SchemaDifference> = buildList {
    val name = source.name
    val targetColumns = target.columns.associateBy { it.name.lowercase() }
    for (column in source.columns) {
      val other = targetColumns[column.name.lowercase()]
      when {
        other == null -> add(SchemaDifference(SchemaDifference.Kind.COLUMN_MISSING, name, column.name))
        columnChanges(column, other).isNotEmpty() ->
          add(SchemaDifference(SchemaDifference.Kind.COLUMN_CHANGED, name, "${column.name}: ${columnChanges(column, other).joinToString(", ")}"))
      }
    }
    val sourceNames = source.columns.map { it.name.lowercase() }.toSet()
    target.columns.filter { it.name.lowercase() !in sourceNames }.forEach { add(SchemaDifference(SchemaDifference.Kind.COLUMN_EXTRA, name, it.name)) }
    if (source.primaryKey.map { it.lowercase() } != target.primaryKey.map { it.lowercase() }) {
      add(SchemaDifference(SchemaDifference.Kind.KEY_CHANGED, name, "PRIMARY KEY (${source.primaryKey.joinToString()}) / (${target.primaryKey.joinToString()})"))
    }
    val sourceKeys = source.foreignKeys.map { keyText(source, it) }.toSet()
    val targetKeys = target.foreignKeys.map { keyText(target, it) }.toSet()
    (sourceKeys - targetKeys).forEach { add(SchemaDifference(SchemaDifference.Kind.KEY_CHANGED, name, "+ $it")) }
    (targetKeys - sourceKeys).forEach { add(SchemaDifference(SchemaDifference.Kind.KEY_CHANGED, name, "- $it")) }
    val sourceIndexes = source.indexes.map(::indexText).toSet()
    val targetIndexes = target.indexes.map(::indexText).toSet()
    (sourceIndexes - targetIndexes).forEach { add(SchemaDifference(SchemaDifference.Kind.INDEX_CHANGED, name, "+ $it")) }
    (targetIndexes - sourceIndexes).forEach { add(SchemaDifference(SchemaDifference.Kind.INDEX_CHANGED, name, "- $it")) }
    if (source.comment.orEmpty() != target.comment.orEmpty()) add(SchemaDifference(SchemaDifference.Kind.COMMENT_CHANGED, name, source.comment.orEmpty()))
  }

  /** The names of the changed parts of a column: type, null, default, identity, comment. */
  private fun columnChanges(source: ColumnDef, target: ColumnDef): List<String> = buildList {
    if (!source.type.trim().equals(target.type.trim(), ignoreCase = true)) add("${target.type} → ${source.type}")
    if (source.nullable != target.nullable) add(if (source.nullable) "NULL" else "NOT NULL")
    if (source.default.orEmpty().trim() != target.default.orEmpty().trim()) add("DEFAULT ${source.default ?: "-"}")
    if (source.autoIncrement != target.autoIncrement) add("IDENTITY")
    if (source.comment.orEmpty() != target.comment.orEmpty()) add("COMMENT")
  }

  private fun keyText(table: TableDef, key: ForeignKeyDef): String {
    val reference = if (key.refSchema == null || key.refSchema == table.schema) key.refTable else "${key.refSchema}.${key.refTable}"
    return "(${key.columns.joinToString()}) → $reference (${key.refColumns.joinToString()})".lowercase() + (key.onDelete?.let { " ON DELETE $it" } ?: "")
  }

  private fun indexText(index: IndexDef): String = "${if (index.unique) "UNIQUE " else ""}${index.name} (${index.columns.joinToString()})".lowercase()

  /**
   * The script that makes [target] equal to [source], in the dialect of [generator]. The new tables come first, then
   * the changed tables. A table that is only in the target is dropped only with [dropExtra].
   */
  fun migration(source: List<TableDef>, target: List<TableDef>, generator: DdlGenerator, targetSchema: String?, dropExtra: Boolean): DdlScript {
    val statements = mutableListOf<String>()
    val warnings = mutableListOf<String>()
    val targets = target.associateBy { it.name.lowercase() }
    val sources = source.associateBy { it.name.lowercase() }
    // A new table can point to another new table, so the tables that others point to come first.
    val missing = source.filter { it.name.lowercase() !in targets }
    for (table in dependencyOrder(missing)) {
      val script = generator.createTable(retarget(table, targetSchema))
      statements += script.statements
      warnings += script.warnings
    }
    for (table in source) {
      val other = targets[table.name.lowercase()] ?: continue
      // The source columns take the names of the target columns, so a change of the case only is no change.
      val wanted = retarget(table, targetSchema).copy(
        name = other.name,
        columns = table.columns.map { column -> other.columns.firstOrNull { it.name.equals(column.name, ignoreCase = true) }?.let { column.copy(name = it.name) } ?: column },
        primaryKeyName = other.primaryKeyName,
      )
      val script = generator.alter(other, wanted)
      statements += script.statements
      warnings += script.warnings
    }
    if (dropExtra) target.filter { it.name.lowercase() !in sources }.forEach { statements += generator.dropTable(it.schema, it.name, view = false) }
    return DdlScript(statements, warnings.distinct())
  }

  /** [table] in the schema [schema]. A foreign key to the old schema of the table points to the new schema. */
  private fun retarget(table: TableDef, schema: String?): TableDef = table.copy(
    schema = schema,
    foreignKeys = table.foreignKeys.map { if (it.refSchema == null || it.refSchema == table.schema) it.copy(refSchema = schema) else it },
  )

  /** The tables in an order where a table comes after the tables that its foreign keys point to. */
  fun dependencyOrder(tables: List<TableDef>): List<TableDef> {
    val byName = tables.associateBy { it.name }
    val done = LinkedHashMap<String, TableDef>()
    val visiting = HashSet<String>()
    fun visit(table: TableDef) {
      if (table.name in done || !visiting.add(table.name)) return
      table.foreignKeys.mapNotNull { byName[it.refTable] }.filter { it.name != table.name }.forEach(::visit)
      done[table.name] = table
    }
    tables.forEach(::visit)
    return done.values.toList()
  }
}
