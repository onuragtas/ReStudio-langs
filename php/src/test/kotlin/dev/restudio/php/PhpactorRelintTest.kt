package dev.restudio.php

import dev.restudio.php.lsp.PhpactorRelint
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DidSaveTextDocumentParams
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.jsonrpc.messages.NotificationMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The time line of the tests is the same as the LSP recording on laravel.io: Phpactor 2026.10.07.0 lints only the
 * last of the documents that open in a short time.
 */
class PhpactorRelintTest {
  private var time = 0L
  private val relint = PhpactorRelint(now = { time })

  private fun at(ms: Long) {
    time = ms
  }

  @Test
  fun `the documents that open together get a new lint one at a time`() {
    relint.opened(A)
    at(100); relint.opened(B)
    at(200); relint.opened(C)
    assertTrue(relint.hasQueue())
    // The engine lints only C: an empty list at the start of the lint, then no diagnostics (a clean file).
    at(1_200); relint.published(C, 0)
    // The IDE is quiet, but the lint of C can still run.
    at(2_000); assertNull(relint.next())
    at(4_300); assertEquals(A, relint.next())
    // The lint of A is not complete: B waits.
    at(6_000); assertNull(relint.next())
    at(6_100); relint.published(A, 3)
    at(7_700); assertEquals(B, relint.next())
    at(8_800); relint.published(B, 0)
    assertFalse(relint.hasQueue())
  }

  @Test
  fun `a document with diagnostics is settled and does not get a new lint`() {
    relint.opened(A)
    at(1_000); relint.published(A, 0)
    at(1_400); relint.published(A, 2)
    at(1_500); relint.opened(B)
    assertFalse(relint.hasQueue())
  }

  @Test
  fun `a clean document is settled after the settle time`() {
    relint.opened(A)
    at(1_000); relint.published(A, 0)
    at(4_000); relint.opened(B)
    assertFalse(relint.hasQueue())
  }

  @Test
  fun `typing in one document does not lint it again`() {
    relint.opened(A)
    for (t in 100L..2_000L step 100) {
      at(t); relint.changed(A)
    }
    assertFalse(relint.hasQueue())
  }

  @Test
  fun `a closed document leaves the queue`() {
    relint.opened(A)
    at(100); relint.opened(B)
    at(200); relint.closed(A)
    assertFalse(relint.hasQueue())
  }

  @Test
  fun `a document gets two new lints at most until the user changes it`() {
    relint.opened(A)
    at(100); relint.opened(B)
    at(1_200); relint.published(B, 1)
    at(2_000); assertEquals(A, relint.next())
    // The lint of A is lost again: the user opens C.
    at(2_100); relint.opened(C)
    at(3_200); relint.published(C, 1)
    at(4_000); assertEquals(A, relint.next())
    at(4_100); relint.opened(D)
    at(5_200); relint.published(D, 1)
    at(6_000); assertNull(relint.next())
    // A user change gives new attempts.
    at(6_100); relint.changed(A)
    at(6_200); relint.opened(E)
    at(7_300); relint.published(E, 1)
    at(8_000); assertEquals(A, relint.next())
  }

  @Test
  fun `the save of the relint is not a user change`() {
    relint.opened(A)
    at(100); relint.opened(B)
    at(1_200); relint.published(B, 1)
    at(2_000); assertEquals(A, relint.next())
    // The filter sees the didSave that the caller sends for A.
    relint.saved(A)
    at(2_100); relint.opened(C)
    at(3_200); relint.published(C, 1)
    at(4_000); assertEquals(A, relint.next())
    relint.saved(A)
    at(4_100); relint.opened(D)
    at(5_200); relint.published(D, 1)
    at(6_000); assertNull(relint.next())
  }

  @Test
  fun `the messages of the connection go to the relint`() {
    assertFalse(relint.observe(open(A)))
    at(100)
    assertTrue(relint.observe(open(B)))
    at(1_200)
    relint.observe(NotificationMessage().apply {
      method = "textDocument/publishDiagnostics"
      params = PublishDiagnosticsParams(B, listOf(Diagnostic()))
    })
    at(2_000)
    assertEquals(A, relint.next())
    relint.observe(NotificationMessage().apply {
      method = "textDocument/didSave"
      params = DidSaveTextDocumentParams(TextDocumentIdentifier(A))
    })
    // The lint of A is not complete when C opens, so A waits again.
    at(2_100)
    assertTrue(relint.observe(open(C)))
  }

  private fun open(uri: String) = NotificationMessage().apply {
    method = "textDocument/didOpen"
    params = DidOpenTextDocumentParams(TextDocumentItem(uri, "php", 1, "<?php\n"))
  }

  private companion object {
    const val A = "file:///p/A.php"
    const val B = "file:///p/B.php"
    const val C = "file:///p/C.php"
    const val D = "file:///p/D.php"
    const val E = "file:///p/E.php"
  }
}
