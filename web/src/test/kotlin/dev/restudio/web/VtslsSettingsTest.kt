package dev.restudio.web

import com.google.gson.JsonParser
import dev.restudio.web.lsp.VtslsLanguageClient
import org.junit.Assert.assertEquals
import org.junit.Test

/** vtsls reads `<language>.suggest.autoImports` (LSP probe, case vtsls-unimported). */
class VtslsSettingsTest {
  @Test
  fun `vtsls gets the auto imports for TypeScript and JavaScript`() {
    assertEquals(
      JsonParser.parseString("""{"typescript":{"suggest":{"autoImports":true}},"javascript":{"suggest":{"autoImports":true}}}"""),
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
}
