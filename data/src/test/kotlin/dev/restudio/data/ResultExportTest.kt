package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.QueryResult
import dev.restudio.data.model.ConsoleStore
import dev.restudio.data.model.ResultExport

class ResultExportTest : BasePlatformTestCase() {
  private val table = QueryResult.Table(
    listOf("id", "note"),
    listOf(listOf("1", "plain"), listOf("2", "a, \"quoted\"\nline"), listOf("3", null)),
    truncated = false,
    millis = 1,
  )

  fun `test writes CSV with quotes only where necessary`() {
    assertEquals("id,note\r\n1,plain\r\n2,\"a, \"\"quoted\"\"\nline\"\r\n3,\r\n", ResultExport.csv(table))
  }

  fun `test writes JSON objects`() {
    assertEquals(
      "[\n  {\"id\": \"1\", \"note\": \"plain\"},\n  {\"id\": \"2\", \"note\": \"a, \\\"quoted\\\"\\nline\"},\n  {\"id\": \"3\", \"note\": null}\n]\n",
      ResultExport.json(table),
    )
  }

  fun `test keeps the console text of a connection`() {
    val id = "test-" + System.nanoTime()
    assertEquals("", ConsoleStore.load(id, "sql"))
    ConsoleStore.save(id, "sql", "SELECT 1;")
    assertEquals("SELECT 1;", ConsoleStore.load(id, "sql"))
    ConsoleStore.delete(id)
    assertEquals("", ConsoleStore.load(id, "sql"))
  }
}
