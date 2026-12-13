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

  /** The SQL of one database for [checkLimits]. [trigger] fills the column `code`, when the database has such triggers. */
  class Limits(val text: String, val autoKey: String, val trigger: List<String> = emptyList())

  /**
   * The check of the NOT NULL columns and of the text length. For each value, the answer of the check must be the answer of
   * the server.
   */
  fun checkLimits(session: DataSession, limits: Limits) {
    val text = limits.text
    session.execute("CREATE TABLE typed_limits (id ${limits.autoKey}, code $text(5) NOT NULL, kind $text(5) DEFAULT 'x' NOT NULL, note $text(5), flag CHAR(3), amount INT)")
    // The name is a pattern for the driver. This table must not give its types to the other one.
    session.execute("CREATE TABLE typedXlimits (id INT PRIMARY KEY, code INT, kind INT, note INT, flag INT NOT NULL)")
    try {
      val query = "SELECT * FROM typed_limits"
      val table = session.execute(query) as QueryResult.Table
      val target = table.editTarget!!
      val (id, code, kind, note, flag) = table.columns
      fun message(row: Map<String, String?>): String? = target.types.firstNotNullOfOrNull { (column, type) ->
        if (column in row) ValueCheck.error(type, row[column]) else ValueCheck.missing(type)
      }
      val rows = listOf(
        mapOf(code to "abcde"), mapOf(code to "abcdef"), mapOf(code to "abcde   "), mapOf(code to ""),
        // Five characters with more than five bytes, and three characters with six UTF-16 units.
        mapOf(code to "\u011f\u00fc\u015fi\u00f6"), mapOf(code to "\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00"),
        mapOf(code to null), mapOf(note to "a"), emptyMap(),
        mapOf(code to "a", kind to null), mapOf(code to "a", note to null), mapOf(code to "a", flag to "abcd"), mapOf(code to "a", flag to "ab"),
      )
      val answers = rows.map { row -> runCatching { session.applyEdits(target, listOf(RowEdit.Insert(row))) }.exceptionOrNull()?.message }
      for ((row, answer) in rows.zip(answers)) assertEquals("$row: $answer", answer == null, message(row) == null)
      assertNotNull(message(mapOf(code to null)))
      assertNull(message(mapOf(code to "abcde")))
      val first = (session.execute("$query ORDER BY id") as QueryResult.Table).rows[0][0]
      assertNotNull(runCatching { session.applyEdits(target, listOf(RowEdit.Update(mapOf(id to first), mapOf(code to null)))) }.exceptionOrNull())

      if (limits.trigger.isNotEmpty()) {
        limits.trigger.forEach(session::execute)
        val filled = (session.execute(query) as QueryResult.Table).editTarget!!
        assertNull(ValueCheck.missing(filled.types[code]))
        assertNull(ValueCheck.error(filled.types[code], null))
        session.applyEdits(filled, listOf(RowEdit.Insert(mapOf(note to "t"))))
        // The trigger does not change the check of the length.
        assertNotNull(ValueCheck.error(filled.types[code], "abcdef"))
      }
    }
    finally {
      session.execute("DROP TABLE typed_limits")
      session.execute("DROP TABLE typedXlimits")
    }
  }

  val POSTGRESQL_LIMITS = Limits("VARCHAR", "SERIAL PRIMARY KEY", listOf(
    "CREATE FUNCTION fill_code() RETURNS trigger LANGUAGE plpgsql AS \$\$ BEGIN NEW.code := 'auto'; RETURN NEW; END \$\$",
    "CREATE TRIGGER fill_code BEFORE INSERT ON typed_limits FOR EACH ROW EXECUTE FUNCTION fill_code()"))
  val MYSQL_LIMITS = Limits("VARCHAR", "INT AUTO_INCREMENT PRIMARY KEY", listOf(
    "CREATE TRIGGER fill_code BEFORE INSERT ON typed_limits FOR EACH ROW SET NEW.code = 'auto'"))
  val SQLITE_LIMITS = Limits("VARCHAR", "INTEGER PRIMARY KEY")
  val ORACLE_LIMITS = Limits("VARCHAR2", "NUMBER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY", listOf(
    "CREATE TRIGGER fill_code BEFORE INSERT ON typed_limits FOR EACH ROW BEGIN :NEW.code := 'auto'; END;"))
  val SQLSERVER_LIMITS = Limits("NVARCHAR", "INT IDENTITY PRIMARY KEY")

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
    Column("c_ints", "integer[]", ColumnKind.ARRAY, "{1,NULL,3}", "{1,x}"),
    Column("c_texts", "text[]", ColumnKind.ARRAY, "{\"a b\",\"\",\"null\",\"say \\\"hi\\\"\",\"c:\\\\d\",x}", "{a,b"),
    Column("c_short", "varchar(3)[]", ColumnKind.ARRAY, "{abc}", "{abcd}"),
    Column("c_bools", "boolean[]", ColumnKind.ARRAY, "{true,f}", "{maybe}", "{t,f}"),
    Column("c_nums", "numeric(5,2)[]", ColumnKind.ARRAY, "{123.45}", "{1234.5}"),
    Column("c_times", "timestamp[]", ColumnKind.ARRAY, "{\"2026-03-04 10:20:30\"}", "{noon}"),
    Column("c_jsons", "jsonb[]", ColumnKind.ARRAY, "{\"{\\\"a\\\": 1}\"}", "{\"{a: 1}\"}"),
    Column("c_grid", "integer[]", ColumnKind.ARRAY, "{{1,2},{3,4}}", "{{1,2},{3,x}}"),
    Column("c_bounds", "integer[]", ColumnKind.ARRAY, "[0:1]={1,2}", "[0:1]=1,2"),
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
