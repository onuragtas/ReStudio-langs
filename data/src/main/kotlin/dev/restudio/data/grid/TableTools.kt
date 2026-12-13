package dev.restudio.data.grid

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.random.Random

/**
 * The difference of the rows of two tables with the same key, and the script that makes the target equal to the
 * source. Only the columns of both tables count.
 */
object TableDiff {
  data class Result(
    val columns: List<String>,
    val onlySource: List<Map<String, String?>>,
    val onlyTarget: List<Map<String, String?>>,
    /** The source row and the target row of each key with other values. */
    val changed: List<Pair<Map<String, String?>, Map<String, String?>>>,
    val same: Int,
  )

  fun compare(
    sourceColumns: List<String>, sourceRows: List<List<String?>>,
    targetColumns: List<String>, targetRows: List<List<String?>>,
    keyColumns: List<String>,
  ): Result {
    val columns = sourceColumns.filter { it in targetColumns }
    require(keyColumns.isNotEmpty() && columns.containsAll(keyColumns)) { "The key columns must be in both tables" }
    fun maps(names: List<String>, rows: List<List<String?>>) = rows.map { row -> columns.associateWith { row[names.indexOf(it)] } }
    val source = maps(sourceColumns, sourceRows).associateBy { row -> keyColumns.map { row[it] } }
    val target = maps(targetColumns, targetRows).associateBy { row -> keyColumns.map { row[it] } }
    val changed = source.filter { (key, row) -> target[key]?.let { it != row } == true }.map { (key, row) -> row to target.getValue(key) }
    return Result(
      columns,
      source.filterKeys { it !in target }.values.toList(),
      target.filterKeys { it !in source }.values.toList(),
      changed,
      source.count { (key, row) -> target[key] == row },
    )
  }

  /** INSERT the rows that only the source has, UPDATE the changed columns, DELETE the rows that only the target has. */
  fun syncScript(result: Result, target: GridSql, keyColumns: List<String>): List<String> = buildList {
    result.onlySource.forEach { add(target.insert(it)) }
    result.changed.forEach { (source, old) ->
      add(target.update(source.filter { (column, value) -> column !in keyColumns && old[column] != value }, keyColumns.associateWith { source[it] }))
    }
    result.onlyTarget.forEach { row -> add(target.delete(keyColumns.associateWith { row[it] })) }
  }
}

/**
 * Makes rows of realistic fake data for a table, from the column names and types. The values keep the length and the
 * precision of the type. A key column with a number type gets no value, so the database gives the key. A column with a
 * type that the generator does not know gets no value too.
 */
class FakeData(private val random: Random = Random.Default) {
  /** One column of the table: its name, its SQL type in lower case, and true for a key column. */
  data class Column(val name: String, val type: String, val key: Boolean = false)

  /** A foreign key: the new rows take the values of [columns] from one of the referenced [rows]. */
  data class Reference(val columns: List<String>, val rows: List<List<String?>>)

  /**
   * Makes [count] rows. [takenKeys] has the keys that the table has, in the order of the key columns. The list is
   * shorter when the references do not give enough new keys.
   */
  fun rows(columns: List<Column>, count: Int, references: List<Reference> = emptyList(), takenKeys: Set<List<String?>> = emptySet()): List<Map<String, String?>> {
    val keys = columns.filter { it.key }.map { it.name }
    val taken = takenKeys.toMutableSet()
    return (0 until count).mapNotNull { index ->
      (1..MAX_TRIES).firstNotNullOfOrNull {
        val row = row(columns, index, references)
        // A key with a missing value comes from the database.
        row.takeIf { keys.isEmpty() || keys.any { it !in row } || taken.add(keys.map(row::get)) }
      }
    }
  }

  private fun row(columns: List<Column>, index: Int, references: List<Reference>): Map<String, String?> {
    val referenced = HashMap<String, String?>()
    for (reference in references) {
      // Without rows in the referenced table, only a null is possible. Then the column gets no value.
      val row = reference.rows.randomOrNull(random)
      reference.columns.forEachIndexed { i, column -> referenced.putIfAbsent(column, row?.get(i)) }
    }
    return buildMap {
      for (column in columns) {
        val value = if (column.name in referenced) referenced[column.name]
        else if (column.key && number(column.type) != null) null
        else value(column, index)
        if (value != null) put(column.name, value)
      }
    }
  }

  private fun sizes(type: String): List<Int> =
    SIZE.find(type)?.let { match -> listOfNotNull(match.groupValues[1].toIntOrNull(), match.groupValues[2].toIntOrNull()) }.orEmpty()

  /** A number that fits [type], or null when the type is not a number type. */
  private fun number(type: String): String? {
    val name = type.substringBefore('(').trim()
    val sizes = sizes(type)
    val integer = INTEGER_TYPE.matches(name)
    if (!integer && DECIMAL_TYPES.none { it in name }) return null
    val scale = if (integer) sizes.getOrElse(1) { 0 } else sizes.getOrElse(1) { if (sizes.isEmpty()) 2 else 0 }
    if (integer && scale == 0) {
      val digits = if ("tiny" in name) 2 else minOf(3, sizes.getOrElse(0) { 3 }).coerceAtLeast(1)
      return random.nextInt(1, TENS[digits]).toString()
    }
    val whole = minOf(4, sizes.getOrElse(0) { 6 } - scale).coerceAtLeast(0)
    val fraction = minOf(2, scale)
    val digits = random.nextInt(0, TENS[whole]).toString()
    return if (fraction == 0) digits else digits + "." + random.nextInt(0, TENS[fraction]).toString().padStart(fraction, '0')
  }

  private fun value(column: Column, index: Int): String? {
    val type = column.type
    val text = type.isBlank() || TEXT_TYPES.any { it in type }
    return when {
      // PostgreSQL gives an array type as `_text`.
      type.startsWith("_") || type.endsWith("[]") -> null
      "uuid" in type || "uniqueidentifier" in type -> UUID.randomUUID().toString()
      column.key && text -> UUID.randomUUID().toString().fit(type)
      "bool" in type -> random.nextBoolean().toString()
      type == "bit" || type == "bit(1)" -> random.nextInt(0, 2).toString()
      "json" in type -> "{\"${WORDS.random(random)}\": ${random.nextInt(1, 1000)}}"
      text -> text(column.name.lowercase(), index).fit(type)
      "timestamp" in type || "datetime" in type -> START.atStartOfDay().plusMinutes(random.nextLong(0, DAYS * 24 * 60)).format(DATE_TIME)
      "date" in type -> START.plusDays(random.nextLong(0, DAYS)).toString()
      type.startsWith("time") -> "%02d:%02d:00".format(random.nextInt(0, 24), random.nextInt(0, 60))
      type.startsWith("year") -> random.nextInt(2000, 2025).toString()
      else -> number(type)
    }
  }

  private fun String.fit(type: String): String = sizes(type).firstOrNull()?.let { take(it).trim() } ?: this

  private fun text(name: String, index: Int): String = when {
    "mail" in name -> "${FIRST.random(random).lowercase()}.${LAST.random(random).lowercase()}${random.nextInt(100, 1000)}$index@example.com"
    "first" in name -> FIRST.random(random)
    "last" in name || "surname" in name -> LAST.random(random)
    "name" in name || "customer" in name || "user" in name -> "${FIRST.random(random)} ${LAST.random(random)}"
    "city" in name -> CITIES.random(random)
    "country" in name -> COUNTRIES.random(random)
    "phone" in name -> "+90 5${random.nextInt(10, 60)} ${random.nextInt(100, 1000)} ${random.nextInt(1000, 10000)}"
    "url" in name || "site" in name -> "https://example.com/${WORDS.random(random)}/$index"
    else -> "${WORDS.random(random)} ${WORDS.random(random)}"
  }

  private companion object {
    const val MAX_TRIES = 50
    const val DAYS = 3L * 365
    val START: LocalDate = LocalDate.of(2020, 1, 1)
    val DATE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
    val SIZE = Regex("""\((\d+)(?:\s*,\s*(\d+))?\)""")
    val INTEGER_TYPE = Regex("""(?:(?:tiny|small|medium|big)?int\d?(?:eger)?|(?:small|big)?serial\d?|number)(?: .*)?""")
    val DECIMAL_TYPES = listOf("decimal", "numeric", "real", "double", "float", "money")
    val TEXT_TYPES = listOf("char", "text", "clob", "string")
    val TENS = listOf(1, 10, 100, 1000, 10_000)
    val FIRST = listOf("Ada", "Alan", "Grace", "Linus", "Ayşe", "Mehmet", "Elif", "Can", "Zeynep", "Emre")
    val LAST = listOf("Lovelace", "Turing", "Hopper", "Torvalds", "Yılmaz", "Kaya", "Demir", "Şahin", "Çelik", "Aydın")
    val CITIES = listOf("İstanbul", "Ankara", "İzmir", "Berlin", "London", "Tokyo", "Paris", "Madrid")
    val COUNTRIES = listOf("Türkiye", "Germany", "United Kingdom", "Japan", "France", "Spain")
    val WORDS = listOf("alpha", "bravo", "delta", "echo", "lima", "nova", "orbit", "pixel", "quartz", "river")
  }
}
