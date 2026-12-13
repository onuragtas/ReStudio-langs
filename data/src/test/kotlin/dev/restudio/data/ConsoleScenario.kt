package dev.restudio.data

import dev.restudio.data.api.DataSession
import dev.restudio.data.api.QueryResult
import dev.restudio.data.console.ErrorPolicy
import dev.restudio.data.console.ExplainPlan
import dev.restudio.data.console.ScriptParser
import dev.restudio.data.console.ScriptRunner
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertNotNull
import junit.framework.TestCase.assertTrue
import kotlin.concurrent.thread

/** The console features on a SQL server: the cancel of a long statement, a script in a transaction and the plans. */
object ConsoleScenario {
  /** [sleep] is a statement that runs for 30 seconds, for example `SELECT pg_sleep(30)`. */
  fun check(session: DataSession, sleep: String) {
    // The cancel comes from another thread while the statement runs.
    val start = System.currentTimeMillis()
    val canceller = thread {
      Thread.sleep(1000)
      session.cancel()
    }
    runCatching { session.execute(sleep) }
    canceller.join()
    assertTrue("The cancel did not stop the statement", System.currentTimeMillis() - start < 15_000)
    assertEquals(listOf(listOf("1")), (session.execute("SELECT 1") as QueryResult.Table).rows)

    // A failed script rolls back its changes.
    session.execute("CREATE TABLE console_items (id INT PRIMARY KEY, name VARCHAR(20))")
    val script = ScriptParser.parse("INSERT INTO console_items VALUES (1, 'a');\nINSERT INTO console_items VALUES (1, 'duplicate');")
    val report = ScriptRunner(session, ErrorPolicy.STOP_ROLLBACK, 0, HashMap(), emptyMap()).run(script)
    assertTrue(report.rolledBack)
    assertEquals(listOf(listOf("0")), (session.execute("SELECT count(*) FROM console_items") as QueryResult.Table).rows)
    ScriptRunner(session, ErrorPolicy.STOP_ROLLBACK, 0, HashMap(), emptyMap())
      .run(ScriptParser.parse("INSERT INTO console_items VALUES (1, 'a');\nINSERT INTO console_items VALUES (2, 'b');"))

    // The plan and the analyze plan. The analyze of a DELETE rolls back.
    val plan = session.explain("SELECT * FROM console_items WHERE id = 1", analyze = false)
    assertNotNull(plan)
    assertTrue(ExplainPlan.table(plan!!, 0).rows.isNotEmpty())
    val analyzed = session.explain("SELECT name FROM console_items ORDER BY name", analyze = true)
    assertNotNull("The analyze must give the real times", analyzed?.actualMillis)
    session.explain("DELETE FROM console_items WHERE id = 2", analyze = true)
    assertEquals(listOf(listOf("2")), (session.execute("SELECT count(*) FROM console_items") as QueryResult.Table).rows)
    session.execute("DROP TABLE console_items")
  }
}
