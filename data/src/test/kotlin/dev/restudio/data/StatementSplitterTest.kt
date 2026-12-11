package dev.restudio.data

import dev.restudio.data.model.StatementSplitter
import junit.framework.TestCase

class StatementSplitterTest : TestCase() {
  private fun statements(text: String) = StatementSplitter.split(text).map { it.substring(text) }

  fun `test splits at semicolons outside strings and comments`() {
    val text = """
      SELECT 'a;b', "x;y", `c;d` FROM t; -- one; two
      /* three; */ UPDATE t SET a = 1;
      # four; five
      DELETE FROM t
    """.trimIndent()
    assertEquals(
      listOf("SELECT 'a;b', \"x;y\", `c;d` FROM t", "-- one; two\n/* three; */ UPDATE t SET a = 1", "# four; five\nDELETE FROM t"),
      statements(text),
    )
  }

  fun `test keeps a dollar-quoted body in one statement`() {
    val text = "CREATE FUNCTION f() RETURNS int AS \$body\$ BEGIN RETURN 1; END; \$body\$ LANGUAGE plpgsql; SELECT \$1"
    assertEquals(2, statements(text).size)
    assertTrue(statements(text)[0].endsWith("LANGUAGE plpgsql"))
  }

  fun `test escaped quotes do not end the string`() {
    assertEquals(listOf("SELECT 'it''s; ok'", "SELECT 'a\\'; b'"), statements("SELECT 'it''s; ok'; SELECT 'a\\'; b';"))
  }

  fun `test a hash inside a line is an operator`() {
    assertEquals(listOf("SELECT data #> '{a}' FROM t", "SELECT 2"), statements("SELECT data #> '{a}' FROM t; SELECT 2"))
  }

  fun `test finds the statement at the caret`() {
    val text = "SELECT 1;\n\nSELECT 2;\n"
    assertEquals("SELECT 1", StatementSplitter.at(text, 3)!!.substring(text))
    assertEquals("SELECT 1", StatementSplitter.at(text, 9)!!.substring(text))
    assertEquals("SELECT 2", StatementSplitter.at(text, 12)!!.substring(text))
    assertEquals("SELECT 2", StatementSplitter.at(text, text.length)!!.substring(text))
    assertNull(StatementSplitter.at("  -- only a comment\n", 2))
  }
}
