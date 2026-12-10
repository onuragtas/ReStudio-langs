package dev.restudio.web

import com.google.gson.JsonParser
import dev.restudio.web.lsp.VtslsLanguageClient
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * vtsls reads `<language>.suggest.autoImports` (LSP probe, case vtsls-unimported) and
 * `typescript.tsserver.experimental.enableProjectDiagnostics` (cases vtsls-closed and vtsls-closed-project).
 */
class VtslsSettingsTest {
  @Test
  fun `vtsls gets the auto imports for TypeScript and JavaScript`() {
    assertEquals(
      JsonParser.parseString(
        """{"typescript":{"suggest":{"autoImports":true},"tsserver":{"experimental":{"enableProjectDiagnostics":false}}},"javascript":{"suggest":{"autoImports":true}}}"""
      ),
      VtslsLanguageClient.settings(null),
    )
  }

  @Test
  fun `the Vue settings stay next to the completion settings`() {
    val vue = JsonParser.parseString("""{"vtsls":{"tsserver":{"globalPlugins":[]}}}""").asJsonObject
    val settings = VtslsLanguageClient.settings(vue)
    assertEquals(vue["vtsls"], settings["vtsls"])
    assertEquals(true, settings["typescript"].asJsonObject["suggest"].asJsonObject["autoImports"].asBoolean)
  }

  @Test
  fun `the project diagnostics setting makes vtsls report the closed files`() {
    val settings = VtslsLanguageClient.settings(null, projectDiagnostics = true)
    val typescript = settings["typescript"].asJsonObject
    assertEquals(true, typescript["tsserver"].asJsonObject["experimental"].asJsonObject["enableProjectDiagnostics"].asBoolean)
    assertEquals(true, typescript["suggest"].asJsonObject["autoImports"].asBoolean)
  }
}
