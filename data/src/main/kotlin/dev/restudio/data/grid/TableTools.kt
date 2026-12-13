package dev.restudio.data.grid

import java.time.LocalDate
import java.time.LocalDateTime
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
 * Makes rows of realistic fake data for a table, from the column names and types. A key column with a number type
 * gets no value, so the database gives the key. A column that the generator does not know gets a short text.
 */
class FakeData(private val random: Random = Random.Default) {
  /** One column of the table: its name, its SQL type in lower case, and true for a key column. */
  data class Column(val name: String, val type: String, val key: Boolean = false)

  fun rows(columns: List<Column>, count: Int): List<Map<String, String?>> = List(count) { index ->
    buildMap {
      for (column in columns) {
        if (column.key && NUMBER_TYPES.any { it in column.type }) continue
        put(column.name, value(column, index))
      }
    }
  }

  private fun value(column: Column, index: Int): String {
    val name = column.name.lowercase()
    val type = column.type
    return when {
      column.key && ("uuid" in type || "char" in type || "text" in type) -> UUID.randomUUID().toString()
      "uuid" in type -> UUID.randomUUID().toString()
      "bool" in type || type == "bit" -> random.nextBoolean().toString()
      "timestamp" in type || "datetime" in type -> LocalDateTime.of(2020, 1, 1, 0, 0).plusMinutes(random.nextLong(0, 3L * 365 * 24 * 60)).toString().replace('T', ' ')
      "date" in type -> LocalDate.of(2020, 1, 1).plusDays(random.nextLong(0, 3L * 365)).toString()
      INTEGER_TYPES.any { it in type } -> random.nextInt(1, 1000).toString()
      DECIMAL_TYPES.any { it in type } -> "%d.%02d".format(random.nextInt(0, 10_000), random.nextInt(0, 100))
      "mail" in name -> "${FIRST.random(random).lowercase()}.${LAST.random(random).lowercase()}$index@example.com"
      "first" in name -> FIRST.random(random)
      "last" in name || "surname" in name -> LAST.random(random)
      "name" in name || "customer" in name || "user" in name -> "${FIRST.random(random)} ${LAST.random(random)}"
      "city" in name -> CITIES.random(random)
      "country" in name -> COUNTRIES.random(random)
      "phone" in name -> "+90 5${random.nextInt(10, 60)} ${random.nextInt(100, 1000)} ${random.nextInt(1000, 10000)}"
      "url" in name || "site" in name -> "https://example.com/${WORDS.random(random)}/$index"
      else -> "${WORDS.random(random)} ${WORDS.random(random)}"
    }
  }

  private companion object {
    val INTEGER_TYPES = listOf("int", "serial", "number")
    val DECIMAL_TYPES = listOf("decimal", "numeric", "real", "double", "float", "money")
    val NUMBER_TYPES = INTEGER_TYPES + DECIMAL_TYPES
    val FIRST = listOf("Ada", "Alan", "Grace", "Linus", "Ayşe", "Mehmet", "Elif", "Can", "Zeynep", "Emre")
    val LAST = listOf("Lovelace", "Turing", "Hopper", "Torvalds", "Yılmaz", "Kaya", "Demir", "Şahin", "Çelik", "Aydın")
    val CITIES = listOf("İstanbul", "Ankara", "İzmir", "Berlin", "London", "Tokyo", "Paris", "Madrid")
    val COUNTRIES = listOf("Türkiye", "Germany", "United Kingdom", "Japan", "France", "Spain")
    val WORDS = listOf("alpha", "bravo", "delta", "echo", "lima", "nova", "orbit", "pixel", "quartz", "river")
  }
}
