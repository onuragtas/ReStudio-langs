package dev.restudio.data.grid

import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.SqlStyle
import dev.restudio.data.model.ResultExport
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The export formats of a result table. CSV and JSON are in [ResultExport]. This object adds Markdown, SQL INSERT
 * statements and an Excel workbook.
 */
object GridExport {
  /** The formats by the file extension. */
  enum class Format(val extension: String) { CSV("csv"), JSON("json"), MARKDOWN("md"), SQL("sql"), XLSX("xlsx") }

  fun format(fileName: String): Format =
    Format.entries.firstOrNull { fileName.endsWith(".${it.extension}", ignoreCase = true) } ?: Format.CSV

  /** The file content. [table] is the quoted table name of the SQL export. */
  fun bytes(format: Format, result: QueryResult.Table, style: SqlStyle, table: String): ByteArray = when (format) {
    Format.CSV -> ResultExport.csv(result).toByteArray()
    Format.JSON -> ResultExport.json(result).toByteArray()
    Format.MARKDOWN -> markdown(result).toByteArray()
    Format.SQL -> sqlInserts(result, style, table).toByteArray()
    Format.XLSX -> xlsx(result)
  }

  /** A Markdown table. A `|` in a cell is escaped, and a line break becomes `<br>`. A null cell is empty. */
  fun markdown(result: QueryResult.Table): String = buildString {
    fun cell(value: String?) = value.orEmpty().replace("|", "\\|").replace("\r\n", "<br>").replace("\n", "<br>")
    append("| ").append(result.columns.joinToString(" | ") { cell(it) }).append(" |\n")
    append("|").append(result.columns.joinToString("|") { " --- " }).append("|\n")
    for (row in result.rows) append("| ").append(row.joinToString(" | ") { cell(it) }).append(" |\n")
  }

  /** One INSERT statement for each row. */
  fun sqlInserts(result: QueryResult.Table, style: SqlStyle, table: String): String {
    val sql = GridSql(style, table)
    return result.rows.joinToString("\n", postfix = "\n") { row -> sql.insert(result.columns.zip(row).toMap()) }
  }

  /**
   * An Excel workbook (Office Open XML) with one sheet. The header row is bold. A number cell is a number; all other
   * cells are inline texts. The plugin has no Excel library, so this writes the few XML parts by hand.
   */
  fun xlsx(result: QueryResult.Table): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
      fun part(name: String, text: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(text.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
      }
      part("[Content_Types].xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/><Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/></Types>""")
      part("_rels/.rels", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""")
      part("xl/workbook.xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Result" sheetId="1" r:id="rId1"/></sheets></workbook>""")
      part("xl/_rels/workbook.xml.rels", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/></Relationships>""")
      part("xl/styles.xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><fonts count="2"><font/><font><b/></font></fonts><fills count="1"><fill/></fills><borders count="1"><border/></borders><cellStyleXfs count="1"><xf/></cellStyleXfs><cellXfs count="2"><xf/><xf fontId="1" applyFont="1"/></cellXfs></styleSheet>""")
      part("xl/worksheets/sheet1.xml", sheet(result))
    }
    return out.toByteArray()
  }

  private fun sheet(result: QueryResult.Table): String = buildString {
    append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""").append('\n')
    append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
    fun row(index: Int, cells: List<String?>, header: Boolean) {
      append("<row r=\"$index\">")
      cells.forEachIndexed { column, value ->
        if (value == null) return@forEachIndexed
        val ref = columnName(column) + index
        val style = if (header) " s=\"1\"" else ""
        if (!header && NUMBER.matches(value)) append("<c r=\"$ref\"$style><v>$value</v></c>")
        else append("<c r=\"$ref\"$style t=\"inlineStr\"><is><t xml:space=\"preserve\">${xml(value)}</t></is></c>")
      }
      append("</row>")
    }
    row(1, result.columns, header = true)
    result.rows.forEachIndexed { i, cells -> row(i + 2, cells, header = false) }
    append("</sheetData></worksheet>")
  }

  /** The Excel name of a column: A, B, ..., Z, AA, AB, ... */
  fun columnName(index: Int): String {
    var n = index + 1
    val name = StringBuilder()
    while (n > 0) {
      val rest = (n - 1) % 26
      name.insert(0, 'A' + rest)
      n = (n - 1) / 26
    }
    return name.toString()
  }

  /** XML text without the characters that XML 1.0 does not allow. */
  private fun xml(text: String): String = buildString {
    for (c in text) {
      when {
        c == '&' -> append("&amp;")
        c == '<' -> append("&lt;")
        c == '>' -> append("&gt;")
        c == '"' -> append("&quot;")
        c < ' ' && c != '\t' && c != '\n' && c != '\r' -> Unit
        else -> append(c)
      }
    }
  }

  /** A number that Excel reads without a change: no leading zero, no plus sign, at most 15 digits. */
  private val NUMBER = Regex("""-?(0|[1-9]\d{0,14})(\.\d{1,15})?""")
}
