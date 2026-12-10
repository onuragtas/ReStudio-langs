package dev.restudio.dotnet

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.dotnet.lsp.RoslynClientFeatures

/**
 * LSP4IJ sends `DocumentDiagnosticParams.identifier` from `LSPDiagnosticFeature.getDiagnosticIdentifier()`. Roslyn LS
 * gives all the diagnostics of a document only without an identifier. The IDE quality test (`DotnetQualityIdeTest`,
 * cases `diag-*`) checks the real server.
 */
class RoslynDiagnosticFeatureTest : BasePlatformTestCase() {
  fun `test Roslyn pulls the diagnostics without an identifier`() {
    assertNull(RoslynClientFeatures().diagnosticFeature.diagnosticIdentifier)
  }
}
