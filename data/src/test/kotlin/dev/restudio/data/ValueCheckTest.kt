package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.fields.ExtendableTextField
import com.intellij.ui.table.JBTable
import com.intellij.openapi.ui.ComboBox
import dev.restudio.data.api.EditTarget
import dev.restudio.data.api.QueryResult
import dev.restudio.data.grid.GridImport
import dev.restudio.data.jdbc.ColumnTypes
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.SqlValues
import dev.restudio.data.types.ColumnKind
import dev.restudio.data.types.DateTimePanel
import dev.restudio.data.types.JsonDialog
import dev.restudio.data.types.Temporal
import dev.restudio.data.types.ValueCheck
import dev.restudio.data.ui.ResultTableModel
import dev.restudio.data.ui.TypedCellEditor

/** The column types, the check of the values, the parameters of Oracle and SQL Server, and the cell editors. */
class ValueCheckTest : BasePlatformTestCase() {
  private fun postgres(name: String, size: Int = 0, scale: Int = 0) = ColumnTypes.of(JdbcDialect.POSTGRESQL, name, size, scale)

  private fun assertGood(type: dev.restudio.data.types.ColumnType, vararg values: String) = values.forEach { assertNull(it, ValueCheck.error(type, it)) }
  private fun assertBad(type: dev.restudio.data.types.ColumnType, vararg values: String) = values.forEach { assertNotNull(it, ValueCheck.error(type, it)) }

  fun `test numbers`() {
    assertGood(postgres("int2"), "0", "-32768", "+32767", " 5 ")
    assertBad(postgres("int2"), "32768", "1.0", "1e2", "", "abc")
    assertGood(postgres("numeric", 5, 2), "999.99", "-0.10", "1.500", ".5", "1e2", "NaN")
    assertBad(postgres("numeric", 5, 2), "1000", "0.001", "1,5", "1e3")
    assertGood(postgres("numeric", 2, 2), "0.25", "0")
    assertBad(postgres("numeric", 2, 2), "1.25")
    // The size of a numeric without a precision is no limit.
    assertGood(postgres("numeric", 131089, 0), "123456789.123456789")
    assertGood(postgres("float8"), "1e300", "-Infinity")
    assertEquals("A value of the type int2 must be between -32768 and 32767.", ValueCheck.error(postgres("int2"), "40000"))
    assertEquals("A value of the type numeric(5,2) can have at most 2 digits after the decimal point.", ValueCheck.error(postgres("numeric", 5, 2), "1.234"))
  }

  fun `test dates and times`() {
    assertGood(postgres("date"), "2026-12-13", "2024-02-29", "infinity", "2026-12-13 00:00:00")
    assertBad(postgres("date"), "2026-02-29", "13.12.2026", "2026-12-13 10:00", "10:00", "2026-12-1310:00")
    assertGood(postgres("time"), "10:20", "10:20:30.123456", "24:00:00")
    assertBad(postgres("time"), "24:01", "10", "10:20+03")
    assertGood(postgres("timestamp"), "2026-12-13", "2026-12-13T10:20", "2026-12-13 10:20:30.5")
    assertBad(postgres("timestamp"), "2026-12-13 10:20:30Z", "now-ish")
    assertGood(postgres("timestamptz"), "2026-12-13 10:20:30Z", "2026-12-13 10:20:30+03", "2026-12-13 10:20:30 +03:30", "2026-12-13 10:20 Europe/Istanbul")
    assertEquals("2026-12-13T10:20:30.50+03", Temporal.parse("2026-12-13 10:20:30.50 +03")!!.text("T"))
  }

  fun `test booleans and JSON`() {
    assertGood(postgres("bool"), "t", "FALSE", "yes", "0")
    assertBad(postgres("bool"), "2", "x")
    // TINYINT(1) can hold other small numbers.
    val tiny = ColumnTypes.of(JdbcDialect.MYSQL, "TINYINT", 1, 0)
    assertGood(tiny, "true", "7")
    assertBad(tiny, "200")
    assertGood(postgres("jsonb"), "{\"a\": [1, null, \"x\"]}", "1", "\"text\"", "null")
    assertBad(postgres("jsonb"), "{a: 1}", "{\"a\": 1", "{} {}", "", "{'a': 1}", "[1,]")
    assertGood(postgres("citext"), "anything")
  }

  fun `test SQLite keeps any number and a date as a number`() {
    fun sqlite(name: String) = ColumnTypes.of(JdbcDialect.SQLITE, name, 0, 0)
    assertGood(sqlite("INTEGER"), "3.5", "99999999999999999999")
    assertBad(sqlite("INTEGER"), "abc")
    assertGood(sqlite("DATETIME"), "1760000000", "2026-12-13 10:20")
    assertBad(sqlite("DATE"), "soon")
    assertEquals(ColumnKind.OTHER, sqlite("INTERVAL").kind)
  }

  fun `test the parameters of Oracle and SQL Server`() {
    val date = ColumnTypes.of(JdbcDialect.ORACLE, "DATE", 7, 0)
    assertEquals(SqlValues.Value("2026-03-04 00:00:00", "TO_DATE(?, 'YYYY-MM-DD HH24:MI:SS')"), SqlValues.of(JdbcDialect.ORACLE, date, "2026-03-04"))
    assertEquals("2026-03-04 10:20:30", SqlValues.of(JdbcDialect.ORACLE, date, "2026-03-04T10:20:30.0").text)
    val zoned = ColumnTypes.of(JdbcDialect.ORACLE, "TIMESTAMP(6) WITH TIME ZONE", 13, 6)
    assertEquals("2026-03-04 10:20:30.5 +03:00", SqlValues.of(JdbcDialect.ORACLE, zoned, "2026-03-04 10:20:30.5 +3:00").text)
    assertEquals("2026-03-04 10:20:30.0 +00:00", SqlValues.of(JdbcDialect.ORACLE, zoned, "2026-03-04 10:20:30Z").text)
    assertTrue("TZR" in SqlValues.of(JdbcDialect.ORACLE, zoned, "2026-03-04 10:20:30 Europe/Istanbul").placeholder)
    assertEquals(SqlValues.Value(null), SqlValues.of(JdbcDialect.ORACLE, date, null))
    val datetime = ColumnTypes.of(JdbcDialect.SQLSERVER, "datetime", 23, 3)
    assertEquals("2026-03-04T10:20:30.123", SqlValues.of(JdbcDialect.SQLSERVER, datetime, "2026-03-04 10:20:30.123").text)
    assertEquals(ColumnKind.INTEGER, ColumnTypes.of(JdbcDialect.SQLSERVER, "int identity", 10, 0).kind)
  }

  private val types = mapOf(
    "id" to postgres("int4"), "price" to postgres("numeric", 5, 2), "active" to postgres("bool"), "day" to postgres("date"), "name" to postgres("text"),
  )

  private fun model() = ResultTableModel().apply {
    set(QueryResult.Table(listOf("id", "price", "active", "day", "name"), listOf(listOf("1", "2.50", "t", "2026-12-13", "ada")), false, 0,
                          EditTarget(listOf("id"), setOf("price", "active", "day", "name"), emptyMap(), canInsert = true, types = types)))
  }

  fun `test the changed cells that do not fit`() {
    val model = model()
    assertTrue(model.errors().isEmpty())
    model.setValueAt("12,5", 0, 1)
    val row = model.addRow(mapOf(0 to "x", 4 to "bob"))
    assertEquals(listOf(0 to 1, row to 0), model.errors().map { it.row to it.column })
    model.setValueAt("12.5", 0, 1)
    model.setValueAt("7", row, 0)
    assertTrue(model.errors().isEmpty())
    // A deleted row writes none of its values.
    model.setValueAt("bad", 0, 3)
    model.toggleDelete(intArrayOf(0))
    assertTrue(model.errors().isEmpty())
  }

  fun `test the length of a text`() {
    val varchar = postgres("varchar", 3)
    assertGood(varchar, "abc", "", "abc  ", "\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00")
    assertEquals("The text has 4 characters, and the type varchar(3) can have at most 3.", ValueCheck.error(varchar, "abcd"))
    // A VARCHAR without a length and an NVARCHAR(MAX) have no limit.
    assertGood(postgres("varchar", Int.MAX_VALUE), "a".repeat(10_000))
    assertGood(ColumnTypes.of(JdbcDialect.SQLSERVER, "nvarchar", 1_073_741_823, 0), "a".repeat(10_000))
    assertBad(ColumnTypes.of(JdbcDialect.SQLSERVER, "nvarchar", 3, 0), "\uD83D\uDE00\uD83D\uDE00")
    val oracle = ColumnTypes.withBytes(ColumnTypes.of(JdbcDialect.ORACLE, "VARCHAR2", 3, 0), 3)
    assertBad(oracle, "abc ", "\u015f\u015f")
    assertEquals("The text has 4 bytes, and the type varchar2(3) can have at most 3 bytes.", ValueCheck.error(oracle, "\u015f\u015f"))
    assertGood(ColumnTypes.of(JdbcDialect.SQLITE, "VARCHAR(3)", 3, 0), "abcdef")
  }

  fun `test the columns that need a value`() {
    val required = postgres("text").copy(required = true, needsValue = true)
    val withDefault = postgres("text").copy(required = true)
    assertNotNull(ValueCheck.error(required, null))
    assertGood(required, "")
    assertBad(required.copy(emptyIsNull = true), "")
    assertNotNull(ValueCheck.missing(required))
    assertNull(ValueCheck.missing(withDefault))

    val model = ResultTableModel()
    model.set(QueryResult.Table(listOf("id", "name", "kind"), listOf(listOf("1", "ada", "x")), false, 0,
                                EditTarget(listOf("id"), setOf("name", "kind"), emptyMap(), canInsert = true, types = mapOf("name" to required, "kind" to withDefault))))
    model.setValueAt(ResultTableModel.NULL, 0, 1)
    assertNotNull(model.error(0, 1))
    model.revert()
    val row = model.addRow()
    // A new row starts empty, so it is red only after a submit.
    assertNull(model.error(row, 1))
    assertEquals(listOf(row to 1), model.errors().map { it.row to it.column })
    model.showMissing = true
    assertNotNull(model.error(row, 1))
    model.setValueAt("bob", row, 1)
    assertTrue(model.errors().isEmpty())

    // The file has no column for the name, so there is one message and not one for each row.
    val errors = GridImport.errors(listOf(mapOf("id" to "1"), mapOf("id" to "2")), mapOf("id" to postgres("int4"), "name" to required, "kind" to withDefault))
    assertEquals(listOf("name: The column is NOT NULL and has no default, so it needs a value."), errors)
  }

  fun `test the import checks the values`() {
    val data = GridImport.csv("id,price,active\n1,2.5,true\n2,12.345,x\n3,,\n")
    val rows = GridImport.inserts(data, GridImport.mapping(data.columns, types.keys.toList()))
    val errors = GridImport.errors(rows, types)
    assertEquals(2, errors.size)
    assertTrue(errors[0], errors[0].startsWith("price, row 2: "))
    assertTrue(GridImport.errors(rows, emptyMap()).isEmpty())
  }

  fun `test the cell editors`() {
    val model = model()
    val table = JBTable(model)
    val editor = TypedCellEditor(project, model)
    fun open(column: Int) = editor.getTableCellEditorComponent(table, model.getValueAt(0, column), true, 0, column)

    val list = open(2) as ComboBox<*>
    assertEquals("true", list.selectedItem)
    assertEquals(listOf("true", "false", ResultTableModel.NULL), (0 until list.itemCount).map(list::getItemAt))
    list.selectedItem = "false"
    assertEquals("f", editor.cellEditorValue)
    list.selectedItem = ResultTableModel.NULL
    assertEquals(ResultTableModel.NULL, editor.cellEditorValue)

    val number = open(1) as ExtendableTextField
    assertTrue(number.extensions.isEmpty())
    assertNull(number.getClientProperty("JComponent.outline"))
    number.text = "2.555"
    assertEquals("error", number.getClientProperty("JComponent.outline"))
    // A number cannot be empty, so the empty text is null. A text can be empty.
    number.text = ""
    assertEquals(ResultTableModel.NULL, editor.cellEditorValue)
    val text = open(4) as ExtendableTextField
    text.text = ""
    assertEquals("", editor.cellEditorValue)
    val date = open(3) as ExtendableTextField
    assertEquals(1, date.extensions.size)
    assertNotNull(date.getActionForKeyStroke(javax.swing.KeyStroke.getKeyStroke("alt DOWN")))

    // A null starts empty and stays null. A new row can also use the default.
    model.setValueAt(ResultTableModel.NULL, 0, 4)
    assertEquals("", (open(4) as ExtendableTextField).text)
    assertEquals(ResultTableModel.NULL, editor.cellEditorValue)
    val row = model.addRow()
    val inserted = editor.getTableCellEditorComponent(table, model.getValueAt(row, 2), true, row, 2) as ComboBox<*>
    assertEquals(ResultTableModel.DEFAULT, inserted.selectedItem)
  }

  fun `test the calendar keeps the fraction and the zone`() {
    val zoned = DateTimePanel(ColumnKind.TIMESTAMP, Temporal.parse("2026-12-13 10:20:30.125+03")) {}
    assertEquals("2026-12-13 10:20:30.125+03", zoned.text())
    assertEquals("2026-12-13", DateTimePanel(ColumnKind.DATE, Temporal.parse("2026-12-13")) {}.text())
    assertEquals("10:20:00", DateTimePanel(ColumnKind.TIME, Temporal.parse("10:20")) {}.text())
  }

  fun `test the JSON format`() {
    assertEquals("{\n  \"a\": null\n}", JsonDialog.format("{\"a\":null}"))
    assertEquals("{broken", JsonDialog.format("{broken"))
  }
}
