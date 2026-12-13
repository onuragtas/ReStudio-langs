package dev.restudio.data

import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.schema.SchemaObjects
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.RowEdit
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertNotNull
import junit.framework.TestCase.assertNull
import junit.framework.TestCase.assertTrue

/**
 * The difficult data for each SQL database: a table name with a space and a Turkish letter, a column with a reserved
 * name, text with Turkish letters, CJK, an emoji and quotes, NULL values, a decimal and a date. The scenario goes
 * through the tree, the preview, the result table edits, the completion and an error.
 */
object SqlScenario {
  /** The SQL of one database. [text] has the unicode prefix of SQL Server (`N`), [date] makes a date literal. */
  class Dialect(
    val quote: (String) -> String,
    val textType: String,
    val decimalType: String,
    val dateType: String,
    val date: (String) -> String = { "DATE '$it'" },
    val text: (String) -> String = { "'" + it.replace("'", "''") + "'" },
    /** The tree path to the tables folder of the table, for example `["public", "tables"]`. */
    val tablesFolder: List<String>,
    /** The name that the database keeps for an unquoted name. Oracle keeps upper case. */
    val stored: (String) -> String = { it },
  )

  const val TABLE = "Sipariş Kalemleri"
  const val VALUE = "Ğüşİçö 漢字 😀 O'Brien \"x\""

  fun check(session: DataSession, d: Dialect) {
    val t = d.quote(TABLE)
    session.execute("CREATE TABLE $t (${d.quote("id")} INT PRIMARY KEY, ${d.quote("select")} ${d.textType}, " +
                    "${d.quote("Fiyat")} ${d.decimalType}, ${d.quote("when")} ${d.dateType})")
    session.execute("INSERT INTO $t VALUES (1, ${d.text(VALUE)}, 99.50, ${d.date("2026-12-13")})")
    session.execute("INSERT INTO $t VALUES (2, NULL, NULL, NULL)")

    // The tree shows the table with its columns.
    var nodes = session.children(null)
    for (name in d.tablesFolder) nodes = session.children(nodes.single { it.name == name })
    val table = nodes.single { it.name == TABLE }
    assertEquals(listOf("id", "select", "Fiyat", "when"), SchemaObjects.columns(session, table).map { it.name })
    assertEquals(NodeKind.KEY, SchemaObjects.columns(session, table).first().kind)

    // The preview keeps every character and the NULL values.
    val preview = session.previewQuery(table)!!
    val rows = session.execute(preview) as QueryResult.Table
    val byId = rows.rows.associateBy { it[0] }
    assertEquals(VALUE, byId.getValue("1")[1])
    assertTrue(byId.getValue("1")[2], byId.getValue("1")[2]!!.startsWith("99.5"))
    assertTrue(byId.getValue("1")[3], byId.getValue("1")[3]!!.startsWith("2026-12-13"))
    assertEquals(listOf("2", null, null, null), byId.getValue("2"))

    // The result table writes the edits back: text with quotes, a NULL, a number and a deleted row.
    assertNotNull("The preview of the table must be editable", rows.editTarget)
    val target = rows.editTarget!!
    assertEquals(listOf("id"), target.keyColumns)
    assertEquals(setOf("select", "Fiyat", "when"), target.editableColumns)
    val changed = "yeni 'değer' \"ü\" 🚀"
    session.applyEdits(target, listOf(
      RowEdit.Update(mapOf("id" to "1"), mapOf("select" to changed, "Fiyat" to null)),
      RowEdit.Update(mapOf("id" to "2"), mapOf("Fiyat" to "12.25")),
    ))
    session.applyEdits(target, listOf(RowEdit.Delete(mapOf("id" to "2"))))
    val after = (session.execute(preview) as QueryResult.Table).rows
    assertEquals(1, after.size)
    assertEquals(changed, after.single()[1])
    assertNull(after.single()[2])

    // The completion knows the table and its columns.
    val info = session.completionModel().tables.single { it.name == TABLE }
    assertEquals(listOf("id", "select", "Fiyat", "when"), info.columns)

    // An error gives a message.
    val error = runCatching { session.execute("SELECT * FROM ${d.quote("no such table")}") }.exceptionOrNull()
    assertTrue(error?.message.orEmpty().isNotBlank())

    // The data editor: a new row, pages with WHERE and ORDER BY, the count, and an editable page.
    session.applyEdits(target, listOf(
      RowEdit.Insert(mapOf("id" to "3", "select" to "eklendi 'ş'")),
      RowEdit.Insert(mapOf("id" to "4", "Fiyat" to "7.5")),
    ))
    val id = d.quote("id")
    val page = session.execute(session.pageQuery(table, "", "$id DESC", 2, 1)!!) as QueryResult.Table
    assertEquals(listOf("3", "1"), page.rows.map { it[0] })
    assertTrue("The page must be editable", page.editTarget?.canInsert == true)
    assertEquals("eklendi 'ş'", page.rows[0][1])
    val filtered = session.execute(session.pageQuery(table, "$id > 1", "", 10, 0)!!) as QueryResult.Table
    assertEquals(setOf("3", "4"), filtered.rows.map { it[0] }.toSet())
    val count = (session.execute(session.countQuery(table, "$id > 1")!!) as QueryResult.Table).rows.single().single()
    assertEquals(2L, count!!.toLong())
    assertTrue(runCatching { session.applyEdits(target, listOf(RowEdit.Insert(mapOf("id" to "3")))) }.isFailure)

    session.execute("DROP TABLE $t")
  }

  val ANSI: (String) -> String = { "\"" + it.replace("\"", "\"\"") + "\"" }
  val BACKTICK: (String) -> String = { "`" + it.replace("`", "``") + "`" }
}
