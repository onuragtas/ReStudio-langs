package dev.restudio.data

import dev.restudio.data.api.DataSession
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.schema.jdbc
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.math.BigDecimal

/**
 * A small shop schema for the transfer tests: the customers, and the orders with a foreign key to them. The same rows
 * go into each dialect, so a check works after a copy to any dialect.
 */
object TransferScenario {
  fun fillShop(session: DataSession, dialect: JdbcDialect, prefix: String = "") {
    val (id, bool, time, blob, bytes) = when (dialect) {
      JdbcDialect.MYSQL -> listOf("int AUTO_INCREMENT", "tinyint(1)", "datetime", "blob", "X'0102'")
      JdbcDialect.POSTGRESQL -> listOf("serial", "boolean", "timestamp", "bytea", "decode('0102', 'hex')")
      else -> listOf("INTEGER", "BOOLEAN", "DATETIME", "BLOB", "X'0102'")
    }
    val (yes, no) = if (dialect == JdbcDialect.POSTGRESQL) "TRUE" to "FALSE" else "1" to "0"
    session.execute("CREATE TABLE ${prefix}customers (id $id PRIMARY KEY, name varchar(40) NOT NULL, vip $bool, born date, joined $time, " +
                    "photo $blob, score decimal(10,2), note text)")
    session.execute("CREATE TABLE ${prefix}orders (id $id PRIMARY KEY, customer int NOT NULL, total decimal(10,2), placed $time, " +
                    "FOREIGN KEY (customer) REFERENCES ${prefix}customers (id))")
    session.execute("CREATE INDEX by_customer ON ${prefix}orders (customer)")
    session.execute("INSERT INTO ${prefix}customers (id, name, vip, born, joined, photo, score, note) VALUES " +
                    "(1, 'Ada', $yes, '1815-12-10', '2026-01-02 03:04:05', $bytes, 12.50, 'it''s'), " +
                    "(2, 'Bob', $no, NULL, '2026-02-03 04:05:06', NULL, 0, NULL), " +
                    "(3, 'Çağrı ü', NULL, '2000-01-01', NULL, NULL, -1.25, 'line\nnext')")
    session.execute("INSERT INTO ${prefix}orders (id, customer, total, placed) VALUES " +
                    "(10, 1, 120.00, '2026-03-01 10:00:00'), (11, 1, 5.50, NULL), (12, 2, 30.00, '2026-03-02 11:30:00'), (13, 3, 0.10, NULL)")
  }

  /** Checks the rows of [fillShop] in [session], through plain JDBC calls. */
  fun checkShop(session: DataSession, prefix: String = "") {
    val connection = session.jdbc()!!.connection
    fun count(table: String) = connection.createStatement().use { s -> s.executeQuery("SELECT COUNT(*) FROM $prefix$table").use { it.next(); it.getLong(1) } }
    assertEquals(3, count("customers"))
    assertEquals(4, count("orders"))
    connection.createStatement().use { statement ->
      statement.executeQuery("SELECT id, name, vip, born, joined, photo, score, note FROM ${prefix}customers ORDER BY id").use { rows ->
        assertTrue(rows.next())
        assertEquals("Ada", rows.getString(2))
        assertTrue(rows.getBoolean(3))
        assertTrue(rows.getString(4), rows.getString(4).startsWith("1815-12-10"))
        assertTrue(rows.getString(5), rows.getString(5).startsWith("2026-01-02 03:04:05"))
        assertArrayEquals(byteArrayOf(1, 2), rows.getBytes(6))
        assertEquals(0, BigDecimal("12.5").compareTo(rows.getBigDecimal(7)))
        assertEquals("it's", rows.getString(8))
        assertTrue(rows.next())
        assertEquals("Bob", rows.getString(2))
        assertEquals(false, rows.getBoolean(3))
        assertNull(rows.getString(4))
        assertNull(rows.getBytes(6))
        assertNull(rows.getString(8))
        assertTrue(rows.next())
        assertEquals("Çağrı ü", rows.getString(2))
        rows.getBoolean(3)
        assertTrue(rows.wasNull())
        assertEquals(0, BigDecimal("-1.25").compareTo(rows.getBigDecimal(7)))
        assertEquals("line\nnext", rows.getString(8))
      }
      statement.executeQuery("SELECT SUM(total), MIN(customer) FROM ${prefix}orders").use { rows ->
        rows.next()
        assertEquals(155.6, rows.getDouble(1), 0.001)
        assertEquals(1, rows.getInt(2))
      }
    }
  }
}
