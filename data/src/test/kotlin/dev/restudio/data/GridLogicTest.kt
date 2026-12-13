package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.EditTarget
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.RowEdit
import dev.restudio.data.api.SqlStyle
import dev.restudio.data.grid.Aggregates
import dev.restudio.data.grid.ChartDialog
import dev.restudio.data.grid.FakeData
import dev.restudio.data.grid.GridFiles
import dev.restudio.data.grid.TableDiff
import dev.restudio.data.grid.ValueTransform
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import dev.restudio.data.grid.ColorRule
import dev.restudio.data.grid.Comparison
import dev.restudio.data.grid.GridExport
import dev.restudio.data.grid.GridHistory
import dev.restudio.data.grid.GridImport
import dev.restudio.data.grid.GridSql
import dev.restudio.data.grid.ImageValues
import dev.restudio.data.grid.SqlFilters
import dev.restudio.data.grid.SqlOrder
import dev.restudio.data.ui.ResultTableModel
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/** The logic of the data grid without a database: SQL text, undo, filters, aggregates, export and import. */
class GridLogicTest : BasePlatformTestCase() {
  private val ansi = SqlStyle("\"")
  private val mysql = SqlStyle("`", backslashEscapes = true)

  fun `test the SQL preview of the pending changes`() {
    val sql = GridSql(ansi, "\"public\".\"orders\"")
    val script = sql.script(listOf(
      RowEdit.Update(mapOf("id" to "1"), mapOf("note" to "O'Brien", "total" to null)),
      RowEdit.Delete(mapOf("id" to "2")),
      RowEdit.Insert(mapOf("note" to "new")),
      RowEdit.Insert(emptyMap()),
    ))
    assertEquals(listOf(
      "UPDATE \"public\".\"orders\" SET \"note\" = 'O''Brien', \"total\" = NULL WHERE \"id\" = '1';",
      "DELETE FROM \"public\".\"orders\" WHERE \"id\" = '2';",
      "INSERT INTO \"public\".\"orders\" (\"note\") VALUES ('new');",
      "INSERT INTO \"public\".\"orders\" DEFAULT VALUES;",
    ), script)
  }

  fun `test the quoting of names and texts`() {
    assertEquals("`a``b`", mysql.name("a`b"))
    assertEquals("'a\\\\b''c'", mysql.literal("a\\b'c"))
    assertEquals("'a\\b'", ansi.literal("a\\b"))
    assertEquals("[x]]y]", SqlStyle("[").name("x]y"))
    assertEquals("\"n\" IS NULL", ansi.equalTo("n", null))
  }

  fun `test the statements of selected rows`() {
    val sql = GridSql(ansi, "\"t\"")
    val rows = listOf(mapOf("id" to "1", "name" to "a"), mapOf("id" to "2", "name" to null))
    assertEquals(listOf("SELECT * FROM \"t\" WHERE \"id\" = '1';", "SELECT * FROM \"t\" WHERE \"id\" = '2';"), sql.forRows(GridSql.Kind.SELECT, rows, listOf("id")))
    assertEquals("UPDATE \"t\" SET \"name\" = NULL WHERE \"id\" = '2';", sql.forRows(GridSql.Kind.UPDATE, rows, listOf("id"))[1])
    // Without a key, all columns identify the row.
    assertEquals("DELETE FROM \"t\" WHERE \"id\" = '2' AND \"name\" IS NULL;", sql.forRows(GridSql.Kind.DELETE, rows, emptyList())[1])
    assertEquals("INSERT INTO \"t\" (\"id\", \"name\") VALUES ('1', 'a');", sql.forRows(GridSql.Kind.INSERT, rows, listOf("id"))[0])
  }

  fun `test undo and redo of the grid changes`() {
    val model = ResultTableModel()
    val history = GridHistory(model)
    model.set(QueryResult.Table(listOf("id", "name"), listOf(listOf("1", "a"), listOf("2", "b")), false, 0,
                                EditTarget(listOf("id"), setOf("name"), emptyMap(), canInsert = true)))
    assertFalse(history.canUndo)
    model.setValueAt("x", 0, 1)
    model.setValueAt("y", 0, 1)
    model.toggleDelete(intArrayOf(1))
    model.addRow(mapOf(1 to "new"))
    assertEquals(3, model.rowCount)
    history.undo()
    assertEquals(2, model.rowCount)
    history.undo()
    assertFalse(model.isDeleted(1))
    history.undo()
    assertEquals("x", model.getValueAt(0, 1))
    history.redo()
    assertEquals("y", model.getValueAt(0, 1))
    // A new change clears the redo steps.
    model.setValueAt("z", 1, 1)
    assertFalse(history.canRedo)
    history.undo()
    history.undo()
    history.undo()
    assertEquals("a", model.getValueAt(0, 1))
    assertFalse(model.hasChanges)
    assertFalse(history.canUndo)
    // New rows clear the history.
    model.setValueAt("q", 0, 1)
    model.set(model.table)
    assertFalse(history.canUndo)
  }

  fun `test the aggregates`() {
    val numbers = Aggregates.of(listOf("1", "2.5", null, "3"))
    assertEquals(Aggregates(4, 1, 3, "1", "3", "6.5", "2.166666666666667"), numbers)
    assertEquals("Count: 4  Sum: 6.5  Avg: 2.166666666666667  Min: 1  Max: 3", numbers.statusText())
    val texts = Aggregates.of(listOf("b", "a", "b"))
    assertEquals(Aggregates(3, 0, 2, "a", "b", null, null), texts)
    assertEquals(Aggregates(1, 1, 0, null, null, null, null), Aggregates.of(listOf(null)))
  }

  fun `test the comparisons and the SQL filters`() {
    assertTrue(Comparison.GREATER.test("10", "9"))
    assertFalse(Comparison.GREATER.test("10", "9x"))
    assertTrue(Comparison.CONTAINS.test("Hello", "ell"))
    assertTrue(Comparison.REGEX.test("a12", "\\d+"))
    assertFalse(Comparison.REGEX.test("a12", "("))
    assertTrue(Comparison.NOT_EQUAL.test(null, "x"))
    assertEquals("(\"n\" <> 'x' OR \"n\" IS NULL)", Comparison.NOT_EQUAL.sql(ansi, "n", "x"))
    assertEquals("`n` IS NULL", Comparison.EQUAL.sql(mysql, "n", null))
    assertEquals("`n` LIKE '%50\\\\%%'", Comparison.CONTAINS.sql(mysql, "n", "50\\%"))
    assertEquals("\"n\" = 'a'", SqlFilters.oneOf(ansi, "n", listOf("a")))
    assertEquals("(\"n\" IN ('a', 'b') OR \"n\" IS NULL)", SqlFilters.oneOf(ansi, "n", listOf("a", null, "b")))
    assertEquals("1 = 0", SqlFilters.oneOf(ansi, "n", emptyList()))
    assertEquals("x = 1", SqlFilters.and(" ", "x = 1"))
    assertEquals("(a = 1 OR b = 2) AND x = 1", SqlFilters.and("a = 1 OR b = 2", "x = 1"))
  }

  fun `test the color rules`() {
    val columns = listOf("id", "status")
    assertTrue(ColorRule("status", Comparison.EQUAL, "late", 0xFF0000).matches(columns, listOf("1", "late")))
    assertFalse(ColorRule("status", Comparison.EQUAL, "late", 0xFF0000).matches(columns, listOf("1", "ok")))
    assertTrue(ColorRule("", Comparison.IS_NULL, null, 0xFF0000).matches(columns, listOf("1", null)))
    assertFalse(ColorRule("missing", Comparison.IS_NULL, null, 0xFF0000).matches(columns, listOf("1", null)))
  }

  fun `test reads an Excel workbook`() {
    val exported = Files.createTempFile("export", ".xlsx")
    val table = QueryResult.Table(listOf("id", "name"), listOf(listOf("1", "a & b"), listOf(null, "007")), false, 0)
    Files.write(exported, GridExport.xlsx(table))
    assertEquals(GridImport.Data(table.columns, table.rows), GridFiles.read(exported))

    // A workbook as Excel writes it: shared and rich strings, date styles, a gap, a formula and an error cell.
    val main = "xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\""
    val rel = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    val file = Files.createTempFile("excel", ".xlsx")
    ZipOutputStream(Files.newOutputStream(file)).use { zip ->
      fun part(name: String, text: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(text.toByteArray())
        zip.closeEntry()
      }
      part("xl/workbook.xml", """<workbook $main xmlns:r="$rel"><sheets><sheet name="Data" sheetId="7" r:id="rId3"/><sheet name="Other" sheetId="1" r:id="rId1"/></sheets></workbook>""")
      part("xl/_rels/workbook.xml.rels", """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Target="worksheets/sheet1.xml"/><Relationship Id="rId3" Target="/xl/worksheets/sheet2.xml"/></Relationships>""")
      part("xl/styles.xml", """<styleSheet $main><numFmts count="2"><numFmt numFmtId="164" formatCode="dd\.mm\.yyyy\ hh:mm"/><numFmt numFmtId="165" formatCode="0.00&quot; days&quot;"/></numFmts><cellStyleXfs><xf numFmtId="14"/></cellStyleXfs><cellXfs><xf numFmtId="0"/><xf numFmtId="14"/><xf numFmtId="164"/><xf numFmtId="165"/><xf numFmtId="20"/></cellXfs></styleSheet>""")
      part("xl/sharedStrings.xml", """<sst $main><si><t>name</t></si><si><t>day</t></si><si><r><t xml:space="preserve">Ada </t></r><r><t>L.</t></r><rPh sb="0" eb="1"><t>x</t></rPh></si></sst>""")
      part("xl/worksheets/sheet1.xml", "<worksheet $main><sheetData/></worksheet>")
      part("xl/worksheets/sheet2.xml", """<worksheet $main><sheetData><row r="1"/><row r="2"><c r="A2" t="s"><v>0</v></c><c r="B2" t="s"><v>1</v></c><c r="D2" t="inlineStr"><is><t>n</t></is></c><c r="E2" t="str"><v>f</v></c></row>""" +
        """<row r="3"><c r="A3" t="s"><v>2</v></c><c r="B3" s="1"><v>46000</v></c><c r="C3"><v>9</v></c><c r="D3"><v>0.30000000000000004</v></c><c r="E3" t="b"><f>1=1</f><v>1</v></c></row>""" +
        """<row r="4"><c r="B4" s="2"><v>46001.75</v></c><c r="D4" s="3"><v>1.5E3</v></c><c r="E4" t="e"><v>#N/A</v></c></row>""" +
        """<row r="5"><c r="A5" s="4"><v>0.5</v></c><c r="B5" s="1"><v>1</v></c></row></sheetData></worksheet>""")
    }
    assertEquals(GridImport.Data(listOf("name", "day", "n", "f"), listOf(
      listOf("Ada L.", "2025-12-09", "0.3", "true"),
      listOf(null, "2025-12-10 18:00:00", "1500", null),
      listOf("12:00:00", "1900-01-01", null, null),
    )), GridFiles.read(file))

    val other = Files.createTempFile("other", ".xlsx")
    ZipOutputStream(Files.newOutputStream(other)).use { it.putNextEntry(ZipEntry("a.txt")) }
    assertEquals("The file is not an Excel workbook (.xlsx).", runCatching { GridFiles.read(other) }.exceptionOrNull()?.message)
  }

  fun `test reads CSV, tab-separated text and JSON`() {
    val csv = GridImport.csv("id;name;note\r\n1;\"a;b\";\n2;\"say \"\"hi\"\"\";\"\"\n\n")
    assertEquals(listOf("id", "name", "note"), csv.columns)
    assertEquals(listOf(listOf("1", "a;b", null), listOf("2", "say \"hi\"", "")), csv.rows)
    assertEquals(listOf(listOf("1", "x\ny"), listOf("2", null)), GridImport.tabbed("1\t\"x\ny\"\n2\t\n"))
    val json = GridImport.json("""[{"id": 1, "tags": ["a"]}, {"id": 2, "name": null, "ok": true}]""")
    assertEquals(listOf("id", "tags", "name", "ok"), json.columns)
    assertEquals(listOf(listOf("1", "[\"a\"]", null, null), listOf("2", null, null, "true")), json.rows)
    val mapping = GridImport.mapping(listOf("ID", "Name", "extra"), listOf("id", "name"))
    assertEquals(listOf("id", "name", null), mapping)
    assertEquals(listOf(mapOf("id" to "1", "name" to "a")), GridImport.inserts(GridImport.Data(listOf("ID", "Name", "extra"), listOf(listOf("1", "a", "z"))), mapping))
  }

  fun `test exports Markdown, SQL and Excel`() {
    val table = QueryResult.Table(listOf("id", "note"), listOf(listOf("1", "a|b\nc"), listOf("2", null)), false, 0)
    assertEquals("| id | note |\n| --- | --- |\n| 1 | a\\|b<br>c |\n| 2 |  |\n", GridExport.markdown(table))
    assertEquals("INSERT INTO \"t\" (\"id\", \"note\") VALUES ('1', 'a|b\nc');\nINSERT INTO \"t\" (\"id\", \"note\") VALUES ('2', NULL);\n",
                 GridExport.sqlInserts(table, ansi, "\"t\""))
    assertEquals(GridExport.Format.XLSX, GridExport.format("out.XLSX"))
    assertEquals(GridExport.Format.CSV, GridExport.format("out.txt"))
    assertEquals(listOf("A", "Z", "AA", "AZ", "BA"), listOf(0, 25, 26, 51, 52).map(GridExport::columnName))
    val parts = HashMap<String, String>()
    ZipInputStream(ByteArrayInputStream(GridExport.xlsx(table))).use { zip ->
      while (true) {
        val entry = zip.nextEntry ?: break
        parts[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
      }
    }
    assertTrue(parts.keys.containsAll(listOf("[Content_Types].xml", "xl/workbook.xml", "xl/worksheets/sheet1.xml", "xl/styles.xml")))
    val sheet = parts.getValue("xl/worksheets/sheet1.xml")
    assertTrue(sheet, sheet.contains("<c r=\"A2\"><v>1</v></c>"))
    assertTrue(sheet, sheet.contains("<c r=\"B1\" s=\"1\" t=\"inlineStr\"><is><t xml:space=\"preserve\">note</t></is></c>"))
    assertFalse(sheet, sheet.contains("r=\"B3\""))
  }

  fun `test the display forms of a column`() {
    assertEquals("68 69", ValueTransform.HEX.apply("hi"))
    assertEquals("hello", ValueTransform.BASE64_DECODED.apply("aGVsbG8="))
    assertEquals("not base64!", ValueTransform.BASE64_DECODED.apply("not base64!"))
    assertEquals("a b&c", ValueTransform.URL_DECODED.apply("a+b%26c"))
    assertEquals("1,234,567.5", ValueTransform.NUMBER.apply("1234567.50"))
    assertEquals("2026-12-13T00:00:00Z", ValueTransform.UNIX_SECONDS.apply("1797120000"))
    assertEquals("1970-01-01T00:00:01Z", ValueTransform.UNIX_MILLIS.apply("1000"))
  }

  fun `test the table data comparison and its script`() {
    val diff = TableDiff.compare(
      listOf("id", "name", "only_source"), listOf(listOf("1", "a", "x"), listOf("2", "b", "y"), listOf("3", "c", "z")),
      listOf("name", "id"), listOf(listOf("a", "1"), listOf("B", "2"), listOf("d", "4")),
      listOf("id"),
    )
    assertEquals(listOf("id", "name"), diff.columns)
    assertEquals(1, diff.same)
    assertEquals(listOf(mapOf("id" to "3", "name" to "c")), diff.onlySource)
    assertEquals(listOf(mapOf("id" to "4", "name" to "d")), diff.onlyTarget)
    assertEquals(1, diff.changed.size)
    assertEquals(listOf(
      "INSERT INTO \"copy\" (\"id\", \"name\") VALUES ('3', 'c');",
      "UPDATE \"copy\" SET \"name\" = 'b' WHERE \"id\" = '2';",
      "DELETE FROM \"copy\" WHERE \"id\" = '4';",
    ), TableDiff.syncScript(diff, GridSql(ansi, "\"copy\""), listOf("id")))
  }

  fun `test the fake data follows the column types`() {
    val rows = FakeData(Random(1)).rows(listOf(
      FakeData.Column("id", "integer", key = true),
      FakeData.Column("email", "varchar(100)"),
      FakeData.Column("total", "numeric(10,2)"),
      FakeData.Column("born", "date"),
      FakeData.Column("active", "boolean"),
      FakeData.Column("code", "uuid"),
    ), 5)
    assertEquals(5, rows.size)
    for (row in rows) {
      assertFalse("id" in row)
      assertTrue(row["email"]!!, row["email"]!!.matches(Regex("[^@ ]+@example\\.com")))
      assertNotNull(row["total"]!!.toBigDecimalOrNull())
      assertNotNull(java.time.LocalDate.parse(row["born"]))
      assertTrue(row["active"] in setOf("true", "false"))
      assertNotNull(java.util.UUID.fromString(row["code"]))
    }
  }

  fun `test the fake data fits the size of the types and the foreign keys`() {
    val rows = FakeData(Random(1)).rows(listOf(
      FakeData.Column("order_id", "int4", key = true),
      FakeData.Column("product_id", "int4", key = true),
      FakeData.Column("score", "numeric(5,2)"),
      FakeData.Column("rate", "decimal(3,3)"),
      FakeData.Column("code", "number(2)"),
      FakeData.Column("level", "tinyint"),
      FakeData.Column("name", "varchar(8)"),
      FakeData.Column("attrs", "jsonb"),
      FakeData.Column("at", "time"),
      FakeData.Column("tags", "_text"),
      FakeData.Column("place", "point"),
      FakeData.Column("owner", "int4"),
    ), 50, listOf(
      FakeData.Reference(listOf("order_id"), listOf(listOf("7"), listOf("8"))),
      FakeData.Reference(listOf("product_id"), listOf(listOf("1"), listOf("2"))),
      FakeData.Reference(listOf("owner"), emptyList()),
    ), setOf(listOf("7", "1")))
    // Two orders and two products give four keys, and the table has one of them.
    assertEquals(setOf("7" to "2", "8" to "1", "8" to "2"), rows.map { it["order_id"] to it["product_id"] }.toSet())
    assertEquals(3, rows.size)
    for (row in rows) {
      assertTrue(row.toString(), row["score"]!!.matches(Regex("\\d{1,3}\\.\\d\\d")))
      assertTrue(row.toString(), row["rate"]!!.matches(Regex("0\\.\\d\\d")))
      assertTrue(row.toString(), row["code"]!!.toInt() in 1..99 && row["level"]!!.toInt() in 1..99)
      assertTrue(row.toString(), row["name"]!!.length <= 8)
      assertTrue(row.toString(), com.google.gson.JsonParser.parseString(row["attrs"]).isJsonObject)
      assertNotNull(java.time.LocalTime.parse(row["at"]))
      assertFalse(row.toString(), "tags" in row || "place" in row || "owner" in row)
    }
  }

  fun `test the chart points`() {
    val rows = listOf(listOf("a", "1"), listOf(null, "2.5"), listOf("c", "x"), listOf("d", null))
    assertEquals(listOf(ChartDialog.Point("a", 1.0), ChartDialog.Point("NULL", 2.5)), ChartDialog.points(rows, 0, 1))
  }

  fun `test reads an image from hex or Base64 text`() {
    val out = java.io.ByteArrayOutputStream()
    javax.imageio.ImageIO.write(java.awt.image.BufferedImage(3, 2, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", out)
    val png = out.toByteArray()
    val hex = png.joinToString("") { "%02x".format(it) }
    assertEquals(3, ImageValues.image("\\x$hex")!!.width)
    assertEquals(2, ImageValues.image("0x" + hex.uppercase())!!.height)
    assertEquals(3, ImageValues.image(java.util.Base64.getEncoder().encodeToString(png))!!.width)
    assertNull(ImageValues.image("hello world"))
    assertNull(ImageValues.image("\\x00112233"))
  }

  fun `test the sort direction of a column in the ORDER BY text`() {
    assertEquals(true, SqlOrder.direction("\"note\"", "note", ansi))
    assertEquals(false, SqlOrder.direction("\"note\" DESC", "note", ansi))
    assertEquals(true, SqlOrder.direction("NOTE asc", "note", ansi))
    assertEquals(false, SqlOrder.direction("id, `note` desc nulls last", "note", mysql))
    assertEquals(true, SqlOrder.direction("id, `note` desc", "id", mysql))
    assertNull(SqlOrder.direction("\"notes\" DESC", "note", ansi))
    assertNull(SqlOrder.direction("", "note", ansi))
    assertNull(SqlOrder.direction("lower(note)", "note", null))
    assertEquals(false, SqlOrder.direction("\"a,\"\"b\" DESC", "a,\"b", ansi))
    assertEquals(listOf("coalesce(a, b) DESC", "'x,y'", "c"), SqlOrder.terms("coalesce(a, b) DESC, 'x,y', c"))
  }
}
