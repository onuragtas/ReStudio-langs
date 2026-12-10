package dev.restudio.dotnet.lsp

import com.redhat.devtools.lsp4ij.client.features.LSPDiagnosticFeature

/**
 * Pulls the diagnostics of an open document from Roslyn LS without an identifier.
 *
 * Roslyn LS 5.13 registers about ten `textDocument/diagnostic` providers with `client/registerCapability`, each with
 * its own identifier (`DocumentCompilerSemantic`, `DocumentAnalyzerSyntax`, `XamlDiagnostics`, ...). The order is not
 * the same in each start. LSP4IJ 0.21 keeps one identifier only (the first registration) and pulls only that provider.
 * When the first one is `XamlDiagnostics`, a C# editor shows no compiler error (recorded in the IDE quality test).
 *
 * Without an identifier, Roslyn LS gives the compiler and the analyzer diagnostics of the document together (recorded
 * with the LSP probe: CS0219 and IDE0059 in one report). LSP4IJ stores them under its own key `lsp4ij.pull`.
 */
class RoslynDiagnosticFeature : LSPDiagnosticFeature() {
  override fun getDiagnosticIdentifier(): String? = null
}
