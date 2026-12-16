package dev.restudio.core.dap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class ProgramInputTest {
  @Test
  fun `the program reads the text of the console`() {
    val input = ProgramInput()
    input.stream.write("lost\n".toByteArray())
    assertTrue(input.open())
    val pipe = Path.of(input.shellArguments[1].substringAfter("< '").removeSuffix("'"))
    val process = ProcessBuilder(listOf(ProgramInput.SHELL) + input.shellArguments + listOf("/bin/sh", "-c", "read a; echo \"\$1 \$a\"", "x", "two words")).start()
    try {
      input.stream.write("çay\n".toByteArray())
      assertTrue(process.waitFor(10, TimeUnit.SECONDS))
      assertEquals("two words çay\n", String(process.inputStream.readAllBytes()))
    }
    finally {
      process.destroyForcibly()
      input.close()
    }
    assertFalse(Files.exists(pipe.parent))
    assertNull(input.shellText)
  }

  @Test
  fun `the shell keeps the exit code of the program`() {
    val input = ProgramInput()
    assertTrue(input.open())
    try {
      val process = ProcessBuilder(listOf(ProgramInput.SHELL) + input.reportingShellArguments + listOf("/bin/sh", "-c", "read a; exit \$a")).start()
      assertNull(input.exitCode)
      input.stream.write("3\n".toByteArray())
      assertTrue(process.waitFor(10, TimeUnit.SECONDS))
      assertEquals(3, process.exitValue())
      assertEquals(3, input.exitCode)
    }
    finally {
      input.close()
    }
  }
}
