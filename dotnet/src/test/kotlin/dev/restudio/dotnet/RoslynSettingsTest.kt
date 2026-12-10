package dev.restudio.dotnet

import dev.restudio.dotnet.lsp.RoslynLanguageClient
import dev.restudio.dotnet.settings.DiagnosticsScope
import dev.restudio.dotnet.settings.DotnetSettings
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

  @Test
  fun `the compiler reports the closed files and the analyzers only the open files by default`() {
    val settings = DotnetSettings()
    assertEquals("fullSolution", RoslynLanguageClient.diagnosticSetting("csharp|background_analysis.dotnet_compiler_diagnostics_scope", settings))
    assertEquals("openFiles", RoslynLanguageClient.diagnosticSetting("csharp|background_analysis.dotnet_analyzer_diagnostics_scope", settings))
    assertEquals("fullSolution", RoslynLanguageClient.diagnosticSetting("visual_basic|background_analysis.dotnet_compiler_diagnostics_scope", settings))
  }

  @Test
  fun `the client sends the scopes of the settings page`() {
    val settings = DotnetSettings()
    settings.compilerDiagnosticsScope = DiagnosticsScope.OPEN_FILES
    settings.analyzerDiagnosticsScope = DiagnosticsScope.NONE
    assertEquals("openFiles", RoslynLanguageClient.diagnosticSetting("csharp|background_analysis.dotnet_compiler_diagnostics_scope", settings))
    assertEquals("none", RoslynLanguageClient.diagnosticSetting("csharp|background_analysis.dotnet_analyzer_diagnostics_scope", settings))
    assertNull(RoslynLanguageClient.diagnosticSetting("csharp|completion.dotnet_show_completion_items_from_unimported_namespaces", settings))
    assertNull(RoslynLanguageClient.diagnosticSetting("fsharp|background_analysis.dotnet_compiler_diagnostics_scope", settings))
    assertNull(RoslynLanguageClient.diagnosticSetting("csharp|background_analysis.dotnet_compiler_diagnostics_scope", null))
  }
}
