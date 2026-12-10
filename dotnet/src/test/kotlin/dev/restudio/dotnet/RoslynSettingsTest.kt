package dev.restudio.dotnet

import dev.restudio.dotnet.lsp.RoslynLanguageClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The sections come from the `workspace/configuration` requests of Roslyn LS 5.13 (LSP probe, case roslyn-unimported). */
class RoslynSettingsTest {
  @Test
  fun `the client shows the items of the namespaces without a using`() {
    assertEquals(true, RoslynLanguageClient.fixedSetting("csharp|completion.dotnet_show_completion_items_from_unimported_namespaces"))
    assertEquals(true, RoslynLanguageClient.fixedSetting("visual_basic|completion.dotnet_show_completion_items_from_unimported_namespaces"))
  }

  @Test
  fun `the client keeps the automatic restore and has no value for other sections`() {
    assertEquals(true, RoslynLanguageClient.fixedSetting("projects.dotnet_enable_automatic_restore"))
    assertNull(RoslynLanguageClient.fixedSetting("csharp|completion.dotnet_provide_regex_completions"))
    assertNull(RoslynLanguageClient.fixedSetting(null))
  }
}
