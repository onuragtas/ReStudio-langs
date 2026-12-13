package dev.restudio.data

import dev.restudio.data.api.DataSession
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.RowEdit
import dev.restudio.data.types.ColumnKind
import dev.restudio.data.types.ValueCheck
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertNotNull
import junit.framework.TestCase.assertNull

/**
 * The column types of a SQL server: the kind of each column, the check of good and bad values, and the write of the good
 * values. It reads each value back, and it finds a row by a key that is a timestamp.
 */
object TypesScenario {
  /** [type] is the SQL type. The database gives [good] back as [shown]. */
  class Column(val name: String, val type: String, val kind: ColumnKind, val good: String, val bad: String?, val shown: String = good)

  fun check(session: DataSession, columns: List<Column>, timestampType: String) {
    session.execute("CREATE TABLE typed_values (id INT PRIMARY KEY, ${columns.joinToString(", ") { "${it.name} ${it.type}" }})")
    session.execute("CREATE TABLE typed_keys (at $timestampType PRIMARY KEY, note VARCHAR(20))")
    try {
      val query = "SELECT * FROM typed_values ORDER BY id"
      val empty = session.execute(query) as QueryResult.Table
      val target = empty.editTarget!!
      val names = columns.associateWith { column -> empty.columns.single { it.equals(column.name, ignoreCase = true) } }
      for ((column, name) in names) {
        val type = target.types.getValue(name)
        assertEquals("The kind of ${column.name} (${type.name})", column.kind, type.kind)
        assertNull("${column.name}: ${column.good}", ValueCheck.error(type, column.good))
        if (column.bad != null) assertNotNull("${column.name}: ${column.bad}", ValueCheck.error(type, column.bad))
      }

      val id = empty.columns[0]
      val good = names.entries.associate { (column, name) -> name to column.good }
      session.applyEdits(target, listOf(RowEdit.Insert(mapOf(id to "1") + good), RowEdit.Insert(mapOf(id to "2") + good.mapValues { null })))
      var rows = (session.execute(query) as QueryResult.Table).rows
      assertEquals(listOf("1") + columns.map { it.shown }, rows[0])
      assertEquals(listOf("2") + columns.map { null }, rows[1])
      // The value that the database shows is good too, and the write of it changes nothing.
      for ((i, name) in names.values.withIndex()) assertNull(name, ValueCheck.error(target.types[name], rows[0][i + 1]))
      session.applyEdits(target, listOf(RowEdit.Update(mapOf(id to "2"), names.values.withIndex().associate { (i, name) -> name to rows[0][i + 1] })))
      rows = (session.execute(query) as QueryResult.Table).rows
      assertEquals(rows[0].drop(1), rows[1].drop(1))

      val keys = session.execute("SELECT * FROM typed_keys") as QueryResult.Table
      val (at, note) = keys.columns
      session.applyEdits(keys.editTarget!!, listOf(RowEdit.Insert(mapOf(at to "2026-03-04 10:20:30", note to "a"))))
      val shown = (session.execute("SELECT * FROM typed_keys") as QueryResult.Table).rows.single()[0]
      session.applyEdits(keys.editTarget, listOf(RowEdit.Update(mapOf(at to shown), mapOf(note to "b"))))
      assertEquals("b", (session.execute("SELECT * FROM typed_keys") as QueryResult.Table).rows.single()[1])
    }
    finally {
      session.execute("DROP TABLE typed_values")
      session.execute("DROP TABLE typed_keys")
    }
  }

  val POSTGRESQL = listOf(
    Column("c_int", "integer", ColumnKind.INTEGER, "-42", "2147483648"),
    Column("c_num", "numeric(5,2)", ColumnKind.DECIMAL, "123.45", "1234.5"),
    Column("c_free", "numeric", ColumnKind.DECIMAL, "12345678901234567890.123456789", "1,5"),
    Column("c_float", "double precision", ColumnKind.FLOAT, "1.5", "x"),
    Column("c_bool", "boolean", ColumnKind.BOOLEAN, "true", "maybe", "t"),
    Column("c_date", "date", ColumnKind.DATE, "2026-03-04", "2026-02-30"),
    Column("c_time", "time", ColumnKind.TIME, "10:20:30", "25:00"),
    Column("c_ts", "timestamp", ColumnKind.TIMESTAMP, "2026-03-04 10:20:30.5", "04.03.2026"),
    Column("c_tstz", "timestamptz", ColumnKind.TIMESTAMP, "infinity", "tomorrow at noon"),
    Column("c_json", "jsonb", ColumnKind.JSON, "{\"a\": 1}", "{a: 1}"),
    Column("c_uuid", "uuid", ColumnKind.OTHER, "0b3b1d3e-6a58-4d1c-9d52-0a8a3a1b2c3d", null),
  )

  val MYSQL = listOf(
    Column("c_int", "INT UNSIGNED", ColumnKind.INTEGER, "4294967295", "-1"),
    Column("c_tiny", "TINYINT", ColumnKind.INTEGER, "-128", "200"),
    Column("c_num", "DECIMAL(5,2)", ColumnKind.DECIMAL, "123.45", "1.234"),
    Column("c_float", "DOUBLE", ColumnKind.FLOAT, "1.5", "x"),
    Column("c_bool", "BOOLEAN", ColumnKind.BOOLEAN, "true", "maybe", "1"),
    Column("c_bit", "BIT(1)", ColumnKind.BOOLEAN, "1", "maybe", "true"),
    Column("c_date", "DATE", ColumnKind.DATE, "2026-03-04", "2026-02-30"),
    Column("c_ts", "DATETIME", ColumnKind.TIMESTAMP, "2026-03-04 10:20:30", "2026-03-04 10"),
    Column("c_json", "JSON", ColumnKind.JSON, "{\"a\": 1}", "{\"a\": 1"),
  )

  val SQLITE = listOf(
    Column("c_int", "INTEGER", ColumnKind.INTEGER, "-42", "x"),
    Column("c_num", "DECIMAL(5,2)", ColumnKind.DECIMAL, "1234.567", "1,5"),
    Column("c_bool", "BOOLEAN", ColumnKind.BOOLEAN, "1", "maybe"),
    Column("c_date", "DATE", ColumnKind.DATE, "2026-03-04", "2026-02-30"),
    Column("c_ts", "DATETIME", ColumnKind.TIMESTAMP, "2026-03-04 10:20:30", "noon"),
    Column("c_json", "JSON", ColumnKind.JSON, "{\"a\": 1}", "{a"),
  )

  val ORACLE = listOf(
    Column("c_int", "NUMBER(5)", ColumnKind.INTEGER, "12345", "123456"),
    Column("c_num", "NUMBER(5,2)", ColumnKind.DECIMAL, "123.45", "1.234"),
    Column("c_free", "NUMBER", ColumnKind.DECIMAL, "1234567.125", "1,5"),
    Column("c_float", "BINARY_DOUBLE", ColumnKind.FLOAT, "1.5", "x"),
    Column("c_bool", "BOOLEAN", ColumnKind.BOOLEAN, "1", "maybe", "true"),
    Column("c_date", "DATE", ColumnKind.TIMESTAMP, "2026-03-04 10:20:30", "04-MAR-26"),
    Column("c_ts", "TIMESTAMP", ColumnKind.TIMESTAMP, "2026-03-04 10:20:30.5", "2026-03-04T25:00"),
    Column("c_tstz", "TIMESTAMP WITH TIME ZONE", ColumnKind.TIMESTAMP, "2026-03-04 10:20:30.5 +03:00", "noon", "2026-03-04 10:20:30.5 +3:00"),
  )

  val SQLSERVER = listOf(
    Column("c_int", "INT", ColumnKind.INTEGER, "-42", "1.5"),
    Column("c_tiny", "TINYINT", ColumnKind.INTEGER, "255", "-1"),
    Column("c_num", "DECIMAL(5,2)", ColumnKind.DECIMAL, "1.2345e2", "1234.5", "123.45"),
    Column("c_float", "FLOAT", ColumnKind.FLOAT, "1.5", "x"),
    Column("c_bool", "BIT", ColumnKind.BOOLEAN, "true", "maybe", "1"),
    Column("c_date", "DATE", ColumnKind.DATE, "2026-03-04", "2026-02-30"),
    Column("c_time", "TIME(0)", ColumnKind.TIME, "10:20:30", "25:00"),
    Column("c_dt", "DATETIME", ColumnKind.TIMESTAMP, "2026-03-04 10:20:30.123", "04.03.2026"),
    Column("c_dt2", "DATETIME2(3)", ColumnKind.TIMESTAMP, "2026-03-04 10:20:30.123", "2026-03-04 10:20:30+03:00"),
    Column("c_dto", "DATETIMEOFFSET(0)", ColumnKind.TIMESTAMP, "2026-03-04 10:20:30 +03:00", "noon"),
  )
}
