package dev.restudio.data.ai

import dev.restudio.data.api.CompletionModel
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.QueryResult
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind

/**
 * The schema facts of one connection that a prompt can show. [tables] has columns only from [AiAccess.COLUMNS], and
 * [samples] has rows only with [AiAccess.SAMPLE_ROWS]. [AiPrompts] checks [access] again before it writes a fact.
 */
data class SchemaContext(
  val kind: DataKind,
  val access: AiAccess,
  val tables: List<CompletionModel.TableInfo> = emptyList(),
  val foreignKeys: List<CompletionModel.ForeignKey> = emptyList(),
  /** Some rows of the tables, by the table name as [tableName] gives it. */
  val samples: Map<String, QueryResult.Table> = emptyMap(),
  /** The texts that a prompt must not contain, for example the host, the user and the password. [AiPrompts] hides them. */
  val hidden: Set<String> = emptySet(),
) {
  companion object {
    fun tableName(table: CompletionModel.TableInfo): String = listOfNotNull(table.schema, table.name).joinToString(".")
  }
}

/** One request to the AI service: the instructions and the message of the user. */
data class AiRequest(val system: String, val user: String)

/** Reads the [SchemaContext] of a connection, as far as its [AiAccess] allows. */
object SchemaContextReader {
  /** The number of tables that get sample rows. */
  const val MAX_SAMPLE_TABLES = 20

  /** Reads the schema of [session]. The call blocks, so do not call it on the EDT. */
  fun read(config: ConnectionConfig, session: DataSession, password: String?): SchemaContext {
    val access = config.effectiveAiAccess
    val hidden = hiddenTexts(config, password)
    if (!access.allows(AiAccess.NAMES)) return SchemaContext(config.kind, access, hidden = hidden)
    val model = session.completionModel()
    val tables = if (access.allows(AiAccess.COLUMNS)) model.tables else model.tables.map { it.copy(columns = emptyList()) }
    val keys = if (access.allows(AiAccess.COLUMNS)) model.foreignKeys else emptyList()
    val samples = if (access.allows(AiAccess.SAMPLE_ROWS)) readSamples(config, session, tables) else emptyMap()
    return SchemaContext(config.kind, access, tables, keys, samples, hidden)
  }

  /** The texts of [config] that identify the server or give access to it. */
  fun hiddenTexts(config: ConnectionConfig, password: String?): Set<String> =
    (config.endpoints().map { it.first } + listOf(config.sshHost, config.user, config.sshUser, config.file, config.url.trim(), password.orEmpty(),
      config.proxyHost, config.proxyUser, config.loginReference, config.awsTarget, config.kubeContext))
      .filter { it.length >= MIN_HIDDEN_LENGTH }.toSet()

  /** A shorter text is not hidden, because it would also hide common words. */
  private const val MIN_HIDDEN_LENGTH = 3

  private fun readSamples(config: ConnectionConfig, session: DataSession, tables: List<CompletionModel.TableInfo>): Map<String, QueryResult.Table> {
    val style = session.sqlStyle() ?: return emptyMap()
    val rows = config.aiSampleRows.coerceIn(1, 50)
    val samples = LinkedHashMap<String, QueryResult.Table>()
    for (table in tables.filter { !it.isView }.take(MAX_SAMPLE_TABLES)) {
      val name = listOfNotNull(table.schema, table.name).joinToString(".") { style.name(it) }
      val query = sampleQuery(config.kind, name, rows)
      val result = runCatching { session.execute(query) }.getOrNull() as? QueryResult.Table ?: continue
      samples[SchemaContext.tableName(table)] = result.copy(rows = result.rows.take(rows))
    }
    return samples
  }

  /** The query of the first [rows] rows of the quoted table [name]. */
  fun sampleQuery(kind: DataKind, name: String, rows: Int): String = when (kind) {
    DataKind.ORACLE -> "SELECT * FROM $name FETCH FIRST $rows ROWS ONLY"
    DataKind.SQLSERVER -> "SELECT TOP $rows * FROM $name"
    else -> "SELECT * FROM $name LIMIT $rows"
  }
}

/** Writes the prompts of the AI features. The prompts contain only the facts of a [SchemaContext]. */
object AiPrompts {
  /** The number of tables that a prompt lists. */
  const val MAX_TABLES = 300

  /** The longest sample value in a prompt. A longer value is cut. */
  const val MAX_VALUE_LENGTH = 100

  /** The name of the query language of a console with the file [extension]. */
  fun language(kind: DataKind, extension: String): String = when (extension) {
    "sql" -> "${kind.displayName} SQL"
    "js" -> "MongoDB shell"
    "redis" -> "Redis commands"
    "es" -> "Elasticsearch REST requests (a method and a path on the first line, then a JSON body)"
    "kafka" -> "Kafka console commands"
    "rabbitmq" -> "RabbitMQ console commands: overview, vhosts, queues, exchanges, bindings <queue>, connections, peek <queue> --count n, " +
                  "publish <exchange> <routing key> <payload> --header k=v, purge <queue>; each takes --vhost"
    "kubectl" -> "kubectl commands without the word kubectl, one on each line, for example: get pods -n shop, describe deployment web -n shop, logs deploy/web --tail 50"
    else -> "${kind.displayName} queries"
  }

  /** The prompt that turns the [question] into a query. The answer must be one code block. */
  fun generateQuery(context: SchemaContext, extension: String, question: String): AiRequest {
    val language = language(context.kind, extension)
    val system = """
      You write $language for a database console. Answer with one query or one short script in a single fenced code block.
      Do not explain. Use only the tables and columns of the schema below, when the schema is given.
      Prefer a read-only query. Do not change data or schema unless the question asks for it.
    """.trimIndent() + "\n\n" + schemaText(context)
    return hide(context, AiRequest(system, question.trim()))
  }

  /** The prompt that explains the [query]. */
  fun explainQuery(context: SchemaContext, extension: String, query: String): AiRequest {
    val system = """
      You explain ${language(context.kind, extension)} to a developer. Say what the query does, step by step, in short sentences.
      Name the risks: changed data, full table scans, missing filters. Suggest a better form when one exists.
    """.trimIndent() + "\n\n" + schemaText(context)
    return hide(context, AiRequest(system, "Explain this query:\n\n${fence(query)}"))
  }

  /** The prompt that explains why the [query] failed with [error]. */
  fun explainError(context: SchemaContext, extension: String, query: String, error: String): AiRequest {
    val system = """
      You help a developer fix a failed ${language(context.kind, extension)} statement. Say the cause of the error in short sentences.
      Then give the corrected statement in a single fenced code block.
    """.trimIndent() + "\n\n" + schemaText(context)
    return hide(context, AiRequest(system, "The statement:\n\n${fence(query)}\n\nThe error:\n\n${fence(error)}"))
  }

  /**
   * The prompt that writes a commit message for [diff]. [recentSubjects] show the style of the repository. [hint] is
   * the text that the user typed before, and tells the intent of the change.
   */
  fun commitMessage(diff: String, recentSubjects: List<String>, hint: String): AiRequest {
    val system = StringBuilder("""
      You write the commit message for a change. Write a short subject line, at most 72 characters, in the imperative mood.
      When the change needs more words, add an empty line and a short body that tells why the change was made.
      Answer with the commit message only: no fenced code block, no quotes, no explanation.
    """.trimIndent())
    if (recentSubjects.isNotEmpty()) {
      system.append("\n\nFollow the style and the language of the last commit subjects of the repository:\n")
      recentSubjects.forEach { system.append("- ").append(it).append('\n') }
    }
    val user = StringBuilder()
    if (hint.isNotBlank()) user.append("The developer describes the change like this:\n${fence(hint)}\n\n")
    user.append("The change:\n```diff\n${diff.trimEnd()}\n```")
    return AiRequest(system.toString().trimEnd(), user.toString())
  }

  /** The schema part of a prompt. It writes only what [SchemaContext.access] allows. */
  fun schemaText(context: SchemaContext): String {
    val access = context.access
    if (!access.allows(AiAccess.NAMES)) return "The schema is not available. Write the query from the question only."
    val text = StringBuilder("The database is ${context.kind.displayName}.\n")
    val tables = context.tables
    if (tables.isEmpty()) return text.append("The schema has no tables.").toString()
    text.append(if (access.allows(AiAccess.COLUMNS)) "The tables and their columns:\n" else "The tables (the columns are not available):\n")
    for (table in tables.take(MAX_TABLES)) {
      text.append("- ").append(SchemaContext.tableName(table))
      if (table.isView) text.append(" (view)")
      if (access.allows(AiAccess.COLUMNS) && table.columns.isNotEmpty()) text.append(": ").append(table.columns.joinToString(", "))
      text.append('\n')
    }
    if (tables.size > MAX_TABLES) text.append("${tables.size - MAX_TABLES} more tables are not shown.\n")
    if (access.allows(AiAccess.COLUMNS) && context.foreignKeys.isNotEmpty()) {
      text.append("The foreign keys:\n")
      for (key in context.foreignKeys.take(MAX_TABLES)) {
        val from = listOfNotNull(key.fromSchema, key.fromTable).joinToString(".")
        val to = listOfNotNull(key.toSchema, key.toTable).joinToString(".")
        text.append("- $from(${key.fromColumns.joinToString(", ")}) -> $to(${key.toColumns.joinToString(", ")})\n")
      }
    }
    if (access.allows(AiAccess.SAMPLE_ROWS) && context.samples.isNotEmpty()) {
      text.append("Some rows of the tables, as tab-separated values:\n")
      for ((name, sample) in context.samples) {
        text.append("$name:\n").append(sample.columns.joinToString("\t")).append('\n')
        for (row in sample.rows) text.append(row.joinToString("\t") { value -> value?.let(::cut) ?: "NULL" }).append('\n')
      }
    }
    return text.toString().trimEnd()
  }

  /** Replaces each [SchemaContext.hidden] text in [request]. The longest text goes first. */
  fun hide(context: SchemaContext, request: AiRequest): AiRequest {
    fun clean(text: String) = context.hidden.sortedByDescending { it.length }.fold(text) { acc, secret -> acc.replace(secret, "***") }
    return AiRequest(clean(request.system), clean(request.user))
  }

  private fun cut(value: String): String {
    val line = value.replace('\n', ' ').replace('\t', ' ')
    return if (line.length > MAX_VALUE_LENGTH) line.take(MAX_VALUE_LENGTH) + "..." else line
  }

  private fun fence(text: String): String = "```\n${text.trim()}\n```"
}
