package dev.restudio.data.console

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.restudio.data.DataBundle
import dev.restudio.data.api.PlanNode
import dev.restudio.data.api.QueryResult
import java.util.Locale

/**
 * Reads the query plans of the databases into [PlanNode] trees, and shows a tree as a result table.
 *
 * The table has one row for each step. The indent of the operation shows the tree. The share column shows the part of
 * the cost or the time that the step itself uses. A large share marks a hot spot.
 */
object ExplainPlan {
  /** A step with this part of the total or more is a hot spot. */
  const val HOT_SHARE = 0.25

  /** The JSON plan of PostgreSQL: `EXPLAIN (FORMAT JSON)`, with or without `ANALYZE`. */
  fun postgres(json: String): PlanNode {
    val top = JsonParser.parseString(json).let { if (it.isJsonArray) it.asJsonArray[0] else it }.asJsonObject
    return postgresNode(top.getAsJsonObject("Plan"))
  }

  private fun postgresNode(plan: JsonObject): PlanNode {
    fun text(name: String) = plan.get(name)?.takeIf { it.isJsonPrimitive }?.asString
    fun number(name: String) = plan.get(name)?.takeIf { it.isJsonPrimitive }?.asDouble
    val relation = text("Relation Name")?.let { name -> text("Alias")?.takeIf { it != name }?.let { "$name $it" } ?: name }
    val detail = listOfNotNull(
      relation?.let { "on $it" },
      text("Index Name")?.let { "using $it" },
      text("Join Type")?.takeIf { text("Node Type")?.contains("Join") == true || text("Node Type") == "Nested Loop" }?.let { "$it join" },
      text("Hash Cond"), text("Merge Cond"), text("Index Cond"), text("Join Filter"), text("Filter"),
      plan.get("Sort Key")?.takeIf { it.isJsonArray }?.asJsonArray?.joinToString(", ", prefix = "sort ") { it.asString },
    ).joinToString(", ")
    val loops = number("Actual Loops") ?: 1.0
    val children = plan.get("Plans")?.takeIf(JsonElement::isJsonArray)?.asJsonArray?.map { postgresNode(it.asJsonObject) }.orEmpty()
    return PlanNode(
      operation = text("Node Type") ?: "?",
      detail = detail,
      cost = number("Total Cost"),
      rows = number("Plan Rows"),
      actualRows = number("Actual Rows")?.let { it * loops },
      actualMillis = number("Actual Total Time")?.let { it * loops },
      children = children,
    )
  }

  /** The text tree of MySQL 8: `EXPLAIN FORMAT=TREE` or `EXPLAIN ANALYZE`. Each level has four more spaces before `->`. */
  fun mysqlTree(text: String): PlanNode? {
    class Step(val indent: Int, val node: MutableNode)
    val roots = mutableListOf<MutableNode>()
    val stack = ArrayDeque<Step>()
    for (line in text.lines()) {
      val arrow = line.indexOf("->")
      if (arrow < 0 || line.substring(0, arrow).isNotBlank()) continue
      val node = mysqlStep(line.substring(arrow + 2).trim())
      while (stack.isNotEmpty() && stack.last().indent >= arrow) stack.removeLast()
      if (stack.isEmpty()) roots += node else stack.last().node.children += node
      stack.addLast(Step(arrow, node))
    }
    return when (roots.size) {
      0 -> null
      1 -> roots.single().build()
      else -> PlanNode(DataBundle.message("explain.query"), children = roots.map { it.build() })
    }
  }

  private class MutableNode(val operation: String, val cost: Double?, val rows: Double?, val actualRows: Double?, val actualMillis: Double?) {
    val children = mutableListOf<MutableNode>()

    fun build(): PlanNode = PlanNode(operation, "", cost, rows, actualRows, actualMillis, children.map { it.build() })
  }

  private fun mysqlStep(text: String): MutableNode {
    val cost = MYSQL_COST.find(text)
    val actual = MYSQL_ACTUAL.find(text)
    val end = listOfNotNull(cost?.range?.first, actual?.range?.first).minOrNull() ?: text.length
    val loops = actual?.groupValues?.get(4)?.toDoubleOrNull() ?: 1.0
    return MutableNode(
      operation = text.substring(0, end).trim(),
      cost = cost?.groupValues?.get(1)?.toDoubleOrNull(),
      rows = cost?.groupValues?.get(2)?.toDoubleOrNull(),
      actualRows = actual?.groupValues?.get(3)?.toDoubleOrNull()?.let { it * loops },
      actualMillis = actual?.groupValues?.get(2)?.toDoubleOrNull()?.let { it * loops },
    )
  }

  private val MYSQL_COST = Regex("""\(cost=(?:[\d.e+]+\.\.)?([\d.e+]+) rows=([\d.e+]+)\)""")
  private val MYSQL_ACTUAL = Regex("""\(actual time=([\d.e+]+)\.\.([\d.e+]+) rows=([\d.e+]+) loops=(\d+)\)""")

  /** The rows of the plain `EXPLAIN` of MySQL and MariaDB. Each row is one table of the query. */
  fun mysqlRows(rows: List<Map<String, String?>>): PlanNode = PlanNode(
    DataBundle.message("explain.query"),
    children = rows.map { row ->
      PlanNode(
        operation = listOfNotNull(row["select_type"], row["table"]).joinToString(" "),
        detail = listOfNotNull(row["type"]?.let { "type $it" }, row["key"]?.let { "key $it" }, row["Extra"]).joinToString(", "),
        rows = row["rows"]?.toDoubleOrNull(),
      )
    },
  )

  /** The rows of `EXPLAIN QUERY PLAN` of SQLite: `id`, `parent` and `detail`. Parent 0 is the top. */
  fun sqlite(rows: List<Map<String, String?>>): PlanNode {
    val byParent = rows.groupBy { it["parent"] ?: "0" }
    fun below(id: String): List<PlanNode> = byParent[id].orEmpty().map { row ->
      PlanNode(row["detail"].orEmpty(), children = below(row["id"].orEmpty()))
    }
    return PlanNode(DataBundle.message("explain.query"), children = below("0"))
  }

  /** The plan as a result table, one row for each step, in the order of a walk from the top. */
  fun table(plan: PlanNode, millis: Long): QueryResult.Table {
    val timed = plan.actualMillis != null
    val total = measure(plan, timed)
    val rows = mutableListOf<List<String?>>()
    fun add(node: PlanNode, depth: Int) {
      val own = measure(node, timed)?.let { value -> value - node.children.sumOf { measure(it, timed) ?: 0.0 } }?.coerceAtLeast(0.0)
      val share = if (own != null && total != null && total > 0) own / total else null
      rows += listOf(
        "    ".repeat(depth) + node.operation,
        node.detail,
        node.cost?.let(::number).orEmpty(),
        node.rows?.let(::number).orEmpty(),
        node.actualRows?.let(::number).orEmpty(),
        node.actualMillis?.let(::number).orEmpty(),
        share?.let { shareText(it) }.orEmpty(),
      )
      node.children.forEach { add(it, depth + 1) }
    }
    add(plan, 0)
    val columns = listOf("operation", "detail", "cost", "rows", "actual.rows", "time", "share").map { DataBundle.message("explain.column.$it") }
    return QueryResult.Table(columns, rows, truncated = false, millis = millis)
  }

  /** The steps that use [HOT_SHARE] of the total or more, by their operation. */
  fun hotSpots(plan: PlanNode): List<String> {
    val timed = plan.actualMillis != null
    val total = measure(plan, timed)?.takeIf { it > 0 } ?: return emptyList()
    val result = mutableListOf<String>()
    fun walk(node: PlanNode) {
      val own = (measure(node, timed) ?: 0.0) - node.children.sumOf { measure(it, timed) ?: 0.0 }
      if (own / total >= HOT_SHARE) result += node.operation
      node.children.forEach(::walk)
    }
    walk(plan)
    return result
  }

  private fun measure(node: PlanNode, timed: Boolean): Double? = if (timed) node.actualMillis else node.cost

  private fun shareText(share: Double): String {
    val percent = String.format(Locale.ROOT, "%.0f %%", share * 100)
    return if (share >= HOT_SHARE) DataBundle.message("explain.hot", percent) else percent
  }

  private fun number(value: Double): String =
    if (value == Math.floor(value) && value < 1e15) value.toLong().toString() else String.format(Locale.ROOT, "%.2f", value)
}
