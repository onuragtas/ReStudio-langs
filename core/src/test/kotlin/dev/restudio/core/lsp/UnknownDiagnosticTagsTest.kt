package dev.restudio.core.lsp

import org.eclipse.lsp4j.CodeActionContext
import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticTag
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.jsonrpc.json.MessageJsonHandler
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UnknownDiagnosticTagsTest {
  /** Reads a diagnostic as lsp4j reads it from the server. The tag -1 is a tag of Roslyn LS. */
  private fun diagnostic(tags: String): Diagnostic =
    MessageJsonHandler(emptyMap()).gson.fromJson("""{"range":{"start":{"line":0,"character":0},"end":{"line":0,"character":1}},"message":"m"$tags}""", Diagnostic::class.java)

  private fun tagsAfter(diagnostic: Diagnostic): List<DiagnosticTag>? {
    val request = RequestMessage().apply {
      method = "textDocument/codeAction"
      params = CodeActionParams(TextDocumentIdentifier("file:///a.cs"), Range(Position(0, 0), Position(0, 1)), CodeActionContext(listOf(diagnostic)))
    }
    UnknownDiagnosticTags.removeFrom(request)
    return diagnostic.tags
  }

  @Test
  fun `test removes the tags of the server`() {
    assertEquals(listOf(DiagnosticTag.Unnecessary), tagsAfter(diagnostic(""","tags":[-1,1]""")))
    assertEquals(emptyList<DiagnosticTag>(), tagsAfter(diagnostic(""","tags":[-1]""")))
    assertNull(tagsAfter(diagnostic("")))
  }
}
