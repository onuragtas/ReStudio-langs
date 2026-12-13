package dev.restudio.data

import dev.restudio.data.api.DataSession
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.RowEdit
import dev.restudio.data.grid.GridSql
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertFalse
import junit.framework.TestCase.assertNotNull
import junit.framework.TestCase.assertTrue

/**
 * The data grid on a SQL server: the foreign keys in both directions, the distinct values of a filter, the literals of
 * the generated SQL, and the edits in the manual commit mode with a savepoint after an error.
 */
object GridScenario {
  /** [tablesFolder] is the tree path to the tables folder, for example `["public", "tables"]`. */
  fun check(session: DataSession, tablesFolder: List<String>) {
    session.execute("CREATE TABLE grid_customers (id INT PRIMARY KEY, name VARCHAR(40))")
    session.execute("CREATE TABLE grid_orders (id INT PRIMARY KEY, customer_id INT, note VARCHAR(100), " +
                    "CONSTRAINT grid_fk FOREIGN KEY (customer_id) REFERENCES grid_customers (id))")
    try {
      session.execute("INSERT INTO grid_customers VALUES (1, 'ada'), (2, 'bob')")
      session.execute("INSERT INTO grid_orders VALUES (1, 1, 'first'), (2, 2, 'second'), (3, 2, NULL)")
      var parent = session.children(null)
      for (name in tablesFolder) parent = session.children(parent.first { it.name.equals(name, ignoreCase = true) })
      val orders = parent.first { it.name == "grid_orders" }
      val customers = parent.first { it.name == "grid_customers" }

      val relation = session.relations(orders).single()
      assertEquals(listOf("customer_id"), relation.fromColumns)
      assertEquals(listOf("id"), relation.toColumns)
      assertEquals(customers.path, relation.to.path)
      assertEquals(orders.path, relation.from.path)
      assertEquals(listOf(relation), session.relations(customers))

      val distinct = session.execute(session.distinctQuery(orders, "customer_id", "id > 0", 10)!!) as QueryResult.Table
      assertEquals(listOf(listOf("1"), listOf("2")), distinct.rows)

      // The literal of the generated SQL keeps quotes and backslashes.
      val style = session.sqlStyle()!!
      val text = "O'Brien \\ \"x\" Ğü"
      val select = session.execute("SELECT * FROM grid_orders ORDER BY id") as QueryResult.Table
      val target = select.editTarget!!
      assertEquals(orders.path, session.tableNode(target)!!.path)
      val sql = GridSql(style, target.handle.getValue("qualified"))
      session.execute(sql.update(mapOf("note" to text), mapOf("id" to "1")).removeSuffix(";"))
      assertEquals(text, note(session, 1))

      // The manual mode: the edits join the transaction, and an error rolls back only the failed edits.
      assertTrue(session.setAutoCommit(false))
      assertFalse(session.isAutoCommit())
      session.execute("UPDATE grid_orders SET note = 'kept' WHERE id = 2")
      val error = runCatching { session.applyEdits(target, listOf(RowEdit.Update(mapOf("id" to "3"), mapOf("missing_column" to "x")))) }
      assertNotNull(error.exceptionOrNull())
      assertEquals("kept", note(session, 2))
      session.applyEdits(target, listOf(RowEdit.Update(mapOf("id" to "3"), mapOf("note" to "edited"))))
      session.rollback()
      assertEquals("second", note(session, 2))
      assertEquals(null, note(session, 3))
      session.execute("UPDATE grid_orders SET note = 'kept' WHERE id = 2")
      session.commit()
      assertTrue(session.setAutoCommit(true))
      assertEquals("kept", note(session, 2))
    }
    finally {
      session.execute("DROP TABLE grid_orders")
      session.execute("DROP TABLE grid_customers")
    }
  }

  private fun note(session: DataSession, id: Int): String? =
    (session.execute("SELECT note FROM grid_orders WHERE id = $id") as QueryResult.Table).rows.single().single()
}
