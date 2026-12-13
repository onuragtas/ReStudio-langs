package dev.restudio.data.grid

import dev.restudio.data.DataBundle
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.IOException
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.nio.file.Path
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Reads the first sheet of an Excel workbook (Office Open XML, `.xlsx`). The first row with a value is the header.
 *
 * A date cell gives an ISO date, and a number cell gives the number without an exponent. A formula gives its last
 * value. An empty cell and an error cell are null.
 */
internal object XlsxReader {
  private const val MAX_PART_BYTES = 256L * 1024 * 1024

  /** The number formats of Excel for dates and times. A file does not define them. */
  private val BUILT_IN_DATES = (14..22) + (45..47)

  fun read(path: Path): GridImport.Data = ZipFile(path.toFile()).use { zip ->
    val workbook = zip.part("xl/workbook.xml") ?: throw IOException(DataBundle.message("import.error.xlsx"))
    val sheet = zip.part(firstSheet(zip, workbook)) ?: throw IOException(DataBundle.message("import.error.xlsx"))
    val strings = zip.part("xl/sharedStrings.xml")?.all("si")?.map(::text).orEmpty()
    val dates = zip.part("xl/styles.xml")?.let(::dateStyles).orEmpty()
    val from1904 = workbook.all("workbookPr").firstOrNull()?.getAttribute("date1904") in setOf("1", "true")
    val rows = sheet.all("row").map { row ->
      val cells = sortedMapOf<Int, String?>()
      var next = 0
      for (cell in row.children("c")) {
        // The reference is optional. Without it, a cell comes after the cell before it.
        val column = cell.getAttribute("r").takeWhile(Char::isLetter).takeIf(String::isNotEmpty)?.let(::columnIndex) ?: next
        next = column + 1
        cells[column] = value(cell, strings, dates, from1904)
      }
      cells
    }.filter { row -> row.values.any { it != null } }
    val header = rows.firstOrNull() ?: return GridImport.Data(emptyList(), emptyList())
    // A column without a name has no meaning for the import.
    val columns = header.filterValues { !it.isNullOrBlank() }
    GridImport.Data(columns.values.map { it.orEmpty().trim() }, rows.drop(1).map { row -> columns.keys.map { row[it] } })
  }

  private fun firstSheet(zip: ZipFile, workbook: Document): String {
    val id = workbook.all("sheet").firstOrNull()?.let { sheet ->
      (0 until sheet.attributes.length).map(sheet.attributes::item).firstOrNull { it.localName == "id" && it.namespaceURI != null }?.nodeValue
    }
    val target = zip.part("xl/_rels/workbook.xml.rels")?.all("Relationship")?.firstOrNull { it.getAttribute("Id") == id }?.getAttribute("Target")
                 ?: return "xl/worksheets/sheet1.xml"
    return if (target.startsWith("/")) target.drop(1) else "xl/$target"
  }

  private fun value(cell: Element, strings: List<String>, dates: Set<Int>, from1904: Boolean): String? {
    val raw = cell.children("v").firstOrNull()?.textContent
    return when (cell.getAttribute("t")) {
      "s" -> raw?.trim()?.toIntOrNull()?.let(strings::getOrNull)
      "inlineStr" -> cell.children("is").firstOrNull()?.let(::text)
      "str", "d" -> raw
      "b" -> raw?.let { (it.trim() == "1").toString() }
      "e" -> null
      else -> raw?.trim()?.toBigDecimalOrNull()?.let { number ->
        if (cell.getAttribute("s").toIntOrNull() ?: 0 in dates) date(number, from1904) else number(number)
      }
    }
  }

  /** Excel keeps 15 digits. The file can have more, for example 0.30000000000000004 for 0.3. */
  private fun number(value: BigDecimal): String =
    value.round(MathContext(15)).let { if (it.signum() == 0) "0" else it.stripTrailingZeros().toPlainString() }

  private fun date(value: BigDecimal, from1904: Boolean): String {
    val days = value.setScale(0, RoundingMode.FLOOR).toLong()
    val seconds = value.subtract(BigDecimal(days)).multiply(BigDecimal(86_400)).setScale(0, RoundingMode.HALF_UP).toLong()
    if (days == 0L && seconds in 1 until 86_400) return LocalTime.ofSecondOfDay(seconds).format(TIME)
    // Excel counts 1900-02-29, a day that did not exist. So the days before it have another start.
    val start = if (from1904) LocalDate.of(1904, 1, 1) else if (days < 60) LocalDate.of(1899, 12, 31) else LocalDate.of(1899, 12, 30)
    val time: LocalDateTime = start.plusDays(days).atStartOfDay().plusSeconds(seconds)
    return if (seconds == 0L) time.toLocalDate().toString() else time.format(DATE_TIME)
  }

  private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss")
  private val DATE_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")

  /** The indexes of the cell styles that show a date or a time. */
  private fun dateStyles(styles: Document): Set<Int> {
    val custom = styles.all("numFmt").filter { isDateFormat(it.getAttribute("formatCode")) }.mapNotNull { it.getAttribute("numFmtId").toIntOrNull() }
    val formats = BUILT_IN_DATES + custom
    val cells = styles.all("cellXfs").firstOrNull()?.children("xf").orEmpty()
    return cells.indices.filter { cells[it].getAttribute("numFmtId").toIntOrNull() in formats }.toSet()
  }

  /** True when [code] has a date letter outside of its quoted, escaped and bracketed parts. */
  private fun isDateFormat(code: String): Boolean =
    code.replace(Regex(""""[^"]*"|\\.|\[[^\]]*]|_."""), "").any { it in "dDmMyYhHsS" }

  /** The text of a string item. A rich text has many runs. The phonetic runs (`rPh`) are not part of the text. */
  private fun text(item: Element): String =
    item.elements().joinToString("") { child ->
      when (child.localName) {
        "t" -> child.textContent
        "r" -> child.children("t").joinToString("") { it.textContent }
        else -> ""
      }
    }

  private fun columnIndex(letters: String): Int = letters.uppercase().fold(0) { index, c -> index * 26 + (c - 'A' + 1) } - 1

  private fun ZipFile.part(name: String): Document? {
    val entry = getEntry(name) ?: return null
    val bytes = getInputStream(entry).use { it.readNBytes((MAX_PART_BYTES + 1).toInt()) }
    if (bytes.size > MAX_PART_BYTES) throw IOException(DataBundle.message("import.error.large"))
    val factory = DocumentBuilderFactory.newInstance().apply {
      isNamespaceAware = true
      // A workbook has no DOCTYPE. Without it, a file cannot read other files or grow in memory.
      setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }
    return factory.newDocumentBuilder().parse(bytes.inputStream())
  }

  private fun Document.all(name: String): List<Element> =
    getElementsByTagNameNS("*", name).let { nodes -> (0 until nodes.length).map { nodes.item(it) as Element } }

  private fun Element.elements(): List<Element> = generateSequence(firstChild) { it.nextSibling }.filterIsInstance<Element>().toList()

  private fun Element.children(name: String): List<Element> = elements().filter { it.localName == name }
}
