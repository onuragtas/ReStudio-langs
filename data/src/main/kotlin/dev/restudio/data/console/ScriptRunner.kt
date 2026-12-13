package dev.restudio.data.console

import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.QueryResult

/** What a script does after a statement fails. */
enum class ErrorPolicy {
  /** Stop, and roll back the changes since the last commit. The script runs in a transaction. */
  STOP_ROLLBACK,

  /** Stop, and keep the changes of the statements before. Each statement commits. */
  STOP_COMMIT,

  /** Run the next statements. Each statement commits. */
  CONTINUE,
}

/**
 * Runs the statements of a script, one after the other, on one session.
 *
 * With [ErrorPolicy.STOP_ROLLBACK], the script runs in a transaction. It commits after each [commitEvery] statements,
 * and at the end. A [commitEvery] of 0 commits only at the end. A data source without transactions, and a statement
 * that commits itself, such as DDL in MySQL, keep their changes.
 */
class ScriptRunner(
  private val session: DataSession,
  private val policy: ErrorPolicy,
  private val commitEvery: Int,
  /** The values of the `@set` variables. The script adds its own `@set` values. */
  val variables: MutableMap<String, String>,
  /** The SQL text of each parameter key that the user typed. */
  private val values: Map<String, String>,
  /** False for a console without parameters, for example Redis. Then the text goes to the session as it is. */
  private val parameters: Boolean = true,
) {
  /** The result of one statement. [result] is null when the statement failed; then [error] has the message. */
  data class Outcome(val text: String, val result: QueryResult?, val error: String?, val millis: Long)

  /** The outcomes in the order of the script. [stopped] is true when an error or a cancel ended the script early. */
  data class Report(val outcomes: List<Outcome>, val stopped: Boolean, val rolledBack: Boolean, val cancelled: Boolean) {
    val errors: Int get() = outcomes.count { it.error != null }
  }

  /** Set it from another thread to stop the script before its next statement. */
  @Volatile
  var cancelled: Boolean = false

  /** Runs [items], which [expand] made. [progress] gets the number of the statement that starts. */
  fun run(items: List<ScriptItem>, progress: (Int) -> Unit = {}): Report {
    val outcomes = mutableListOf<Outcome>()
    // In the manual commit mode, the user commits. Then the script does not commit and does not roll back.
    val transaction = policy == ErrorPolicy.STOP_ROLLBACK && session.isAutoCommit() && session.setAutoCommit(false)
    var stopped = false
    var rolledBack = false
    var position = 1
    var sinceCommit = 0
    try {
      for (item in items) {
        if (cancelled) {
          stopped = true
          break
        }
        when (item) {
          is ScriptItem.SetVariable -> variables[item.name] = resolve(item.value, position).also { position = it.second }.first
          is ScriptItem.Include -> Unit
          is ScriptItem.Statement -> {
            val (text, next) = resolve(item.text, position)
            position = next
            progress(outcomes.size + 1)
            val start = System.nanoTime()
            val result = runCatching { session.execute(text) }
            val millis = (System.nanoTime() - start) / 1_000_000
            outcomes += Outcome(text, result.getOrNull(), result.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }, millis)
            if (result.isSuccess && transaction && commitEvery > 0 && ++sinceCommit >= commitEvery) {
              session.commit()
              sinceCommit = 0
            }
            if (result.isFailure && policy != ErrorPolicy.CONTINUE || cancelled) {
              stopped = true
              break
            }
          }
        }
      }
      if (transaction) {
        if (stopped) {
          session.rollback()
          rolledBack = true
        }
        else session.commit()
      }
    }
    finally {
      if (transaction) session.setAutoCommit(true)
    }
    return Report(outcomes, stopped, rolledBack, cancelled)
  }

  private fun resolve(text: String, position: Int): Pair<String, Int> =
    if (parameters) resolve(text, position, variables, values) else text to position

  companion object {
    private const val MAX_INCLUDE_DEPTH = 10

    /**
     * Puts the values into the parameters of [text] and gives the next positional number. A named parameter or a
     * variable takes its value from [variables] first, then from [values]. A positional parameter takes it from [values].
     */
    fun resolve(text: String, position: Int, variables: Map<String, String>, values: Map<String, String>): Pair<String, Int> {
      val parameters = QueryParameters.find(text, position)
      val known = HashMap<String, String>()
      for (parameter in parameters) {
        val value = if (parameter.kind == QueryParameters.Kind.POSITIONAL) values[parameter.key] else variables[parameter.key] ?: values[parameter.key]
        if (value != null) known[parameter.key] = value
      }
      return QueryParameters.substitute(text, parameters, known) to position + parameters.count { it.kind == QueryParameters.Kind.POSITIONAL }
    }

    /**
     * Replaces each `@include` with the items of its file. [read] gives the text of a path. A file that includes itself
     * stops at a depth of [MAX_INCLUDE_DEPTH].
     */
    fun expand(items: List<ScriptItem>, read: (String) -> String, depth: Int = 0): List<ScriptItem> = items.flatMap { item ->
      if (item !is ScriptItem.Include) return@flatMap listOf(item)
      check(depth < MAX_INCLUDE_DEPTH) { DataBundle.message("script.include.depth", item.path) }
      expand(ScriptParser.parse(read(item.path)), read, depth + 1)
    }

    /**
     * The parameters of [items] that need a value from the user, in their order and without repeats. A variable that
     * [known] has, or that an `@set` before it sets, needs no value.
     */
    fun missing(items: List<ScriptItem>, known: Set<String>): List<QueryParameters.Parameter> {
      val set = known.toMutableSet()
      val result = LinkedHashMap<String, QueryParameters.Parameter>()
      var position = 1
      for (item in items) {
        val text = when (item) {
          is ScriptItem.SetVariable -> item.value
          is ScriptItem.Statement -> item.text
          is ScriptItem.Include -> continue
        }
        val parameters = QueryParameters.find(text, position)
        position += parameters.count { it.kind == QueryParameters.Kind.POSITIONAL }
        parameters.filter { it.kind == QueryParameters.Kind.POSITIONAL || it.key !in set }.forEach { result.putIfAbsent(it.key, it) }
        if (item is ScriptItem.SetVariable) set += item.name
      }
      return result.values.toList()
    }

    /** The result table that lists each statement of [report] with its result and time. */
    fun summary(report: Report): QueryResult.Table {
      val rows = report.outcomes.mapIndexed { index, outcome ->
        val result = when (val value = outcome.result) {
          null -> DataBundle.message("console.error", outcome.error.orEmpty())
          is QueryResult.Message -> value.text
          is QueryResult.Table -> DataBundle.message("script.result.rows", value.rows.size)
        }
        listOf((index + 1).toString(), outcome.text.replace(Regex("\\s+"), " ").trim(), result, outcome.millis.toString())
      }
      val columns = listOf("number", "statement", "result", "time").map { DataBundle.message("script.column.$it") }
      return QueryResult.Table(columns, rows, truncated = false, millis = report.outcomes.sumOf { it.millis })
    }
  }
}
