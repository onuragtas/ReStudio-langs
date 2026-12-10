package dev.restudio.go

import com.google.gson.Gson
import com.intellij.execution.configurations.GeneralCommandLine
import dev.restudio.go.lsp.GoplsConnectionProvider
import org.junit.Assert.assertEquals
import org.junit.Test

/** The values come from the LSP probe, case gopls-unimported. */
class GoplsInitializationOptionsTest {
  @Test
  fun `gopls gets completeUnimported in the initialization options`() {
    val options = GoplsConnectionProvider(GeneralCommandLine("gopls")).getInitializationOptions(null)
    assertEquals("""{"completeUnimported":true}""", Gson().toJson(options))
  }
}
