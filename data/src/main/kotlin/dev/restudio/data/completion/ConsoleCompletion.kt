package dev.restudio.data.completion

import dev.restudio.data.api.CompletionModel
import dev.restudio.data.elastic.ElasticRequest
import dev.restudio.data.elastic.ElasticSession
import dev.restudio.data.kafka.KafkaCommand
import dev.restudio.data.model.StatementSplitter
import dev.restudio.data.mongo.MongoSession

/**
 * Finds the completion items at the caret of a console. It reads only the text, so it does not need a PSI.
 *
 * SQL: after `FROM`, `JOIN`, `INTO`, `UPDATE` and `TABLE` it offers the tables. After `alias.` it offers the columns of
 * the table with that alias. After `schema.` it offers the tables of the schema. Elsewhere it offers the columns of the
 * tables in the statement, the tables and the keywords.
 */
object ConsoleCompletion {
  enum class Kind { SCHEMA, TABLE, VIEW, COLUMN, KEYWORD, METHOD, JOIN }

  data class Item(val text: String, val kind: Kind, val detail: String? = null)

  /** The [prefix] is the text before the caret that the items replace. */
  data class Result(val prefix: String, val items: List<Item>)

  fun complete(extension: String?, model: CompletionModel, text: CharSequence, offset: Int): Result = when (extension) {
    "redis" -> redis(model, text, offset)
    "kafka" -> kafka(model, text, offset)
    "rabbitmq" -> rabbit(model, text, offset)
    "kubectl" -> kubectl(text, offset)
    "es" -> elastic(model, text, offset)
    "js" -> mongo(model, text, offset)
    else -> sql(model, text, offset)
  }

  /** The verbs of kubectl at the start of a line, then the kinds of resources. */
  fun kubectl(text: CharSequence, offset: Int): Result {
    val line = text.subSequence(0, offset).toString().substringAfterLast('\n')
    val words = line.trimStart().split(Regex("\\s+"))
    val prefix = words.last()
    val items = when (words.size) {
      1 -> listOf("get", "describe", "logs", "top", "rollout", "events", "explain", "api-resources", "version", "auth", "scale", "delete", "apply", "label", "annotate")
        .map { Item(it, Kind.METHOD) }
      2 -> dev.restudio.data.k8s.KubeKind.entries.map { Item(it.resource, Kind.TABLE) }
      else -> listOf("-n", "--all-namespaces", "-l", "--tail", "-c", "--previous", "-o").map { Item(it, Kind.KEYWORD) }
    }
    return Result(prefix, items.filter { it.text.startsWith(prefix, ignoreCase = true) })
  }

  fun sql(model: CompletionModel, text: CharSequence, offset: Int): Result {
    val statement = StatementSplitter.at(text, offset)?.takeIf { offset >= it.startOffset }
    val start = statement?.startOffset?.coerceAtMost(offset) ?: 0
    val end = maxOf(statement?.endOffset ?: text.length, offset)
    val before = text.subSequence(start, offset).toString()
    val whole = text.subSequence(start, end).toString()
    val prefix = before.takeLastWhile { it.isLetterOrDigit() || it == '_' || it == '$' }
    val beforePrefix = before.dropLast(prefix.length)

    if (beforePrefix.endsWith(".")) {
      val qualifier = unquote(beforePrefix.dropLast(1).takeLastWhile { it.isLetterOrDigit() || it == '_' || it == '"' || it == '`' })
      val aliases = aliases(whole)
      val table = aliases[qualifier.lowercase()]?.let { find(model, it) } ?: find(model, qualifier)
      val items = mutableListOf<Item>()
      table?.columns?.forEach { items += Item(it, Kind.COLUMN, table.name) }
      model.tables.filter { it.schema.equals(qualifier, ignoreCase = true) }.forEach { items += tableItem(it) }
      return Result(prefix, items)
    }

    if (TABLE_CONTEXT.containsMatchIn(beforePrefix)) {
      // After JOIN, the foreign keys of the tables before give whole join clauses first.
      val joins = if (JOIN_CONTEXT.containsMatchIn(beforePrefix)) joins(model, aliases(before)) else emptyList()
      val items = joins + model.tables.map(::tableItem) + schemas(model)
      return Result(prefix, items)
    }

    val items = mutableListOf<Item>()
    val referenced = aliases(whole).values.mapNotNull { find(model, it) }.distinct()
    for (table in referenced) table.columns.forEach { items += Item(it, Kind.COLUMN, table.name) }
    model.tables.forEach { items += tableItem(it) }
    model.keywords.forEach { items += Item(it, Kind.KEYWORD) }
    return Result(prefix, items)
  }

  /** The first word of a line is a command. The other words are values, so they get no items. */
  fun redis(model: CompletionModel, text: CharSequence, offset: Int): Result {
    val lineStart = text.lastIndexOf('\n', offset - 1) + 1
    val before = text.subSequence(lineStart, offset).toString()
    if (before.trimStart().any { it.isWhitespace() }) return Result("", emptyList())
    return Result(before.trimStart(), model.keywords.map { Item(it, Kind.KEYWORD) })
  }

  /** The first word is a command; the word after a topic command is a topic; a word that starts with `--` is an option. */
  fun kafka(model: CompletionModel, text: CharSequence, offset: Int): Result {
    val lineStart = text.lastIndexOf('\n', offset - 1) + 1
    val before = text.subSequence(lineStart, offset).toString().trimStart()
    val prefix = before.takeLastWhile { !it.isWhitespace() }
    val words = before.dropLast(prefix.length).split(Regex("\\s+")).filter { it.isNotEmpty() }
    return when {
      words.isEmpty() -> Result(prefix, model.keywords.map { Item(it, Kind.KEYWORD) })
      prefix.startsWith("-") -> Result(prefix, KafkaCommand.OPTIONS.map { Item(it, Kind.KEYWORD) })
      words.size == 1 && words[0] in TOPIC_COMMANDS -> Result(prefix, model.tables.map { Item(it.name, Kind.TABLE) })
      else -> Result(prefix, emptyList())
    }
  }

  /** The command names, the options, and the queues after a command that takes a queue. */
  fun rabbit(model: CompletionModel, text: CharSequence, offset: Int): Result {
    val lineStart = text.lastIndexOf('\n', offset - 1) + 1
    val before = text.subSequence(lineStart, offset).toString().trimStart()
    val prefix = before.takeLastWhile { !it.isWhitespace() }
    val words = before.dropLast(prefix.length).split(Regex("\\s+")).filter { it.isNotEmpty() }
    return when {
      words.isEmpty() -> Result(prefix, model.keywords.map { Item(it, Kind.KEYWORD) })
      prefix.startsWith("-") -> Result(prefix, dev.restudio.data.rabbitmq.RabbitSession.OPTIONS.map { Item(it, Kind.KEYWORD) })
      words.size == 1 && words[0] in setOf("peek", "purge", "bindings") -> Result(prefix, model.tables.map { Item(it.name, Kind.TABLE) })
      else -> Result(prefix, emptyList())
    }
  }

  /** On the method line: the indices and the API paths. In the body: the fields of the index in the path and the query words. */
  fun elastic(model: CompletionModel, text: CharSequence, offset: Int): Result {
    val request = StatementSplitter.requests(text).lastOrNull { it.startOffset <= offset }
    val lineStart = text.lastIndexOf('\n', offset - 1) + 1
    val line = text.subSequence(lineStart, offset).toString()
    if (request == null || lineStart <= request.startOffset) {
      val prefix = line.takeLastWhile { !it.isWhitespace() && it != '/' }
      if (!line.trimStart().contains(' ')) return Result(prefix, ElasticRequest.METHODS.map { Item(it, Kind.KEYWORD) })
      return Result(prefix, model.tables.map { Item(it.name, Kind.TABLE) } + ElasticSession.KEYWORDS.filter { it.startsWith("_") }.map { Item(it, Kind.KEYWORD) })
    }
    val path = text.subSequence(request.startOffset, text.indexOf('\n', request.startOffset).let { if (it < 0) text.length else it })
      .toString().trim().substringAfter(' ').trim().removePrefix("/")
    val table = find(model, path.substringBefore('/').substringBefore('?'))
    val prefix = line.takeLastWhile { it.isLetterOrDigit() || it == '_' || it == '.' }
    val fields = table?.columns.orEmpty().map { Item(it, Kind.COLUMN, table?.name) }
    return Result(prefix, fields + ElasticSession.KEYWORDS.filter { it.first().isLowerCase() }.map { Item(it, Kind.KEYWORD) })
  }

  /** `db.` → collections; `db.orders.` → methods; inside the arguments → the fields of the collection and the operators. */
  fun mongo(model: CompletionModel, text: CharSequence, offset: Int): Result {
    val lineStart = text.lastIndexOf('\n', offset - 1) + 1
    val before = text.subSequence(lineStart, offset).toString()
    val prefix = before.takeLastWhile { it.isLetterOrDigit() || it == '_' || it == '$' }
    val beforePrefix = before.dropLast(prefix.length)
    MONGO_COLLECTION.find(beforePrefix)?.let {
      return Result(prefix, model.tables.map { table -> Item(table.name, Kind.TABLE) } +
                            listOf(Item("runCommand", Kind.METHOD), Item("getCollection", Kind.METHOD)))
    }
    MONGO_METHOD.find(beforePrefix)?.let {
      return Result(prefix, model.keywords.map { Item(it, Kind.METHOD) })
    }
    MONGO_ARGUMENT.find(beforePrefix)?.let { match ->
      val table = find(model, match.groupValues[1])
      val fields = table?.columns.orEmpty().map { Item(it, Kind.COLUMN, table?.name) }
      return Result(prefix, fields + MongoSession.OPERATORS.map { Item(it, Kind.KEYWORD) })
    }
    return Result(prefix, emptyList())
  }

  /**
   * The join clauses to and from the tables of [aliases], from the foreign keys, for example
   * `customers c ON c.id = o.customer_id`.
   */
  fun joins(model: CompletionModel, aliases: Map<String, String>): List<Item> {
    // One alias for each table: the short alias when the statement has one, else the table name.
    val tables = LinkedHashMap<String, String>()
    for ((alias, table) in aliases) {
      val name = unquote(table.substringAfterLast('.')).lowercase()
      if (name !in tables || tables[name] == name) tables[name] = alias
    }
    val used = aliases.keys.toMutableSet()
    val result = mutableListOf<Item>()
    fun add(other: String, otherColumns: List<String>, alias: String, columns: List<String>) {
      val base = other.filter { it.isLetter() }.take(1).lowercase().ifEmpty { "t" }
      val otherAlias = generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base$it" }.first { it !in used }
      val condition = otherColumns.indices.joinToString(" AND ") { "$otherAlias.${otherColumns[it]} = $alias.${columns[it]}" }
      result += Item("$other $otherAlias ON $condition", Kind.JOIN, other)
    }
    for ((name, alias) in tables) {
      for (key in model.foreignKeys) {
        if (key.fromTable.equals(name, ignoreCase = true)) add(key.toTable, key.toColumns, alias, key.fromColumns)
        if (key.toTable.equals(name, ignoreCase = true)) add(key.fromTable, key.fromColumns, alias, key.toColumns)
      }
    }
    return result.distinctBy { it.text }
  }

  private fun tableItem(table: CompletionModel.TableInfo) =
    Item(table.name, if (table.isView) Kind.VIEW else Kind.TABLE, table.schema)

  private fun schemas(model: CompletionModel) =
    model.tables.mapNotNull { it.schema }.distinct().map { Item(it, Kind.SCHEMA) }

  /** The table with this name; a name without a schema prefers the `public` schema. */
  private fun find(model: CompletionModel, name: String): CompletionModel.TableInfo? {
    val parts = name.split('.').map(::unquote)
    val tableName = parts.last()
    val schema = parts.getOrNull(parts.size - 2)
    val matches = model.tables.filter { it.name.equals(tableName, ignoreCase = true) && (schema == null || it.schema.equals(schema, ignoreCase = true)) }
    return matches.firstOrNull { it.schema == null || it.schema == "public" } ?: matches.firstOrNull()
  }

  /** The alias (or the table name itself) → the table name, for each table after FROM, JOIN, UPDATE and INTO. */
  fun aliases(statement: String): Map<String, String> {
    val result = LinkedHashMap<String, String>()
    for (match in TABLE_REFERENCE.findAll(statement)) {
      val table = match.groupValues[1]
      val alias = match.groupValues[2].takeIf { it.isNotEmpty() && it.uppercase() !in NOT_ALIASES }
      result[unquote(table.substringAfterLast('.')).lowercase()] = table
      if (alias != null) result[alias.lowercase()] = table
    }
    return result
  }

  private fun unquote(name: String) = name.trim().removeSurrounding("\"").removeSurrounding("`")

  private val JOIN_CONTEXT = Regex("""(?i)\bjoin\s+$""")
  private val TABLE_CONTEXT = Regex("""(?i)\b(from|join|into|update|table)\s+((?:[\w"`.]+\s*(?:\w+\s*)?,\s*)*)$""")
  private val TABLE_REFERENCE = Regex("""(?i)\b(?:from|join|update|into)\s+((?:[\w"`]+\.)?[\w"`]+)(?:\s+(?:as\s+)?([A-Za-z_]\w*))?""")
  private val NOT_ALIASES = setOf(
    "WHERE", "JOIN", "INNER", "LEFT", "RIGHT", "FULL", "CROSS", "ON", "USING", "ORDER", "GROUP", "LIMIT", "SET", "VALUES",
    "HAVING", "UNION", "OFFSET", "RETURNING", "SELECT", "NATURAL", "OUTER", "WINDOW", "FOR",
  )
  private val TOPIC_COMMANDS = setOf("describe", "consume", "produce", "delete-topic")
  private val MONGO_COLLECTION = Regex("""\bdb\.$""")
  private val MONGO_METHOD = Regex("""\bdb\.(?:\w+|getCollection\([^)]*\))\.(?:\w+\([^)]*\)\.)*$""")
  private val MONGO_ARGUMENT = Regex("""\bdb\.(\w+)\.\w+\((?:[^()]|\([^()]*\))*$""")
}
