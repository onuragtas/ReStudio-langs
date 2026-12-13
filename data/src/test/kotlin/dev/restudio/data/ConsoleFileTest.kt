package dev.restudio.data

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.ui.DataConsoleFile

class ConsoleFileTest : BasePlatformTestCase() {
  /** The console editor needs a document. The IDE knows no file type for redis, kafka and es. */
  fun `test every console has a document`() {
    for (extension in listOf("sql", "redis", "kafka", "es", "js")) {
      val file = DataConsoleFile("id", "local", extension, "PING")
      assertFalse(extension, file.fileType.isBinary)
      assertEquals(extension, "PING", FileDocumentManager.getInstance().getDocument(file)?.text)
    }
  }
}
