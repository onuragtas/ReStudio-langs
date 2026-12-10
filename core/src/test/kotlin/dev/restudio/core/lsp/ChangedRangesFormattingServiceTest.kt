package dev.restudio.core.lsp

import com.intellij.formatting.service.FormattingService
import com.intellij.formatting.service.FormattingServiceUtil
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.impl.DocumentImpl
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.codeStyle.CodeStyleManager
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit
import java.util.concurrent.CompletableFuture

/**
 * Makes sure that "Reformat code" with "Only VCS changed text" formats all the changed ranges, and only them.
 *
 * The server in this test obeys the range, as the servers that `tools/lsp-probe` recorded (see
 * `.lsp-traces/<case>.jsonl`, step `rangeFormatting`): it edits only the lines in the range. It puts spaces around
 * `=`.
 */
class ChangedRangesFormattingServiceTest : BasePlatformTestCase() {
  private val requests = ArrayList<Range>()

  // The service needs the application, thus the test makes it in setUp.
  private lateinit var service: ChangedRangesFormattingService

  private fun testService() = object : ChangedRangesFormattingService() {
    override fun canFormat(file: PsiFile): Boolean = true

    override fun findRangeFormatter(file: PsiFile): RangeFormatter {
      val lines = PsiDocumentManager.getInstance(file.project).getDocument(file)!!.text.split('\n')
      return RangeFormatter { range ->
        requests += range
        val end = if (range.end.character == 0) range.end.line - 1 else range.end.line
        val edits = (range.start.line..end).mapNotNull { line ->
          val formatted = lines[line].replace(Regex(" *= *"), " = ")
          if (formatted == lines[line]) null else TextEdit(Range(Position(line, 0), Position(line, lines[line].length)), formatted)
        }
        CompletableFuture.completedFuture(edits)
      }
    }
  }

  override fun setUp() {
    super.setUp()
    service = testService()
    ExtensionTestUtil.maskExtensions(
      FormattingService.EP_NAME,
      listOf(service) + FormattingService.EP_NAME.extensionList,
      testRootDisposable,
    )
  }

  fun `test only the changed lines are formatted`() {
    val file = myFixture.configureByText("main.txt", "a=1\nb=2\nc=3\nd=4\ne=5\nf=6\n").containingFile
    // Two hunks: line 1 and lines 3-4. The IDE gives line ranges.
    reformatChangedText(file, listOf(lines(file, 1, 1), lines(file, 3, 4)))
    assertEquals("a=1\nb = 2\nc=3\nd = 4\ne = 5\nf=6\n", file.text)
    // One request for each hunk. LSP4IJ 0.21.0 sends only the first range.
    assertEquals(2, requests.size)
    assertEquals(listOf(1, 3), requests.map { it.start.line })
  }

  fun `test ranges that overlap become one request`() {
    val file = myFixture.configureByText("main.txt", "a=1\nb=2\nc=3\n").containingFile
    reformatChangedText(file, listOf(lines(file, 1, 1), lines(file, 0, 1)))
    assertEquals("a = 1\nb = 2\nc=3\n", file.text)
    assertEquals(1, requests.size)
  }

  fun `test the service applies only to ranges`() {
    val file = myFixture.configureByText("main.txt", "a=1\n").containingFile
    val real = ChangedRangesFormattingService()
    assertFalse(real.canFormat(file))
    assertFalse(service.canFormat(file, *emptyArray()))
    assertTrue(service.canFormat(file, FormattingService.Feature.FORMAT_FRAGMENTS))
    // A whole file goes to a different service (LSP4IJ for a file of a language server).
    assertNotSame(service, FormattingServiceUtil.findService(file, true, true))
    assertSame(service, FormattingServiceUtil.findService(file, true, false))
  }

  fun `test merge of ranges`() {
    val merged = ChangedRangesFormattingService.mergeRanges(listOf(TextRange(10, 20), TextRange(0, 5), TextRange(5, 8), TextRange(15, 30)))
    assertEquals(listOf(TextRange(0, 8), TextRange(10, 30)), merged)
  }

  fun `test edits of two ranges that overlap`() {
    val document = DocumentImpl("0123456789")
    val edits = listOf(
      edit(2, 4, "x"),
      edit(2, 4, "x"), // The same edit from a different range.
      edit(3, 6, "y"), // Overlaps the first edit.
      edit(8, 8, "z"),
    )
    assertEquals("01x4567z89", ChangedRangesFormattingService.applyEdits(document, edits))
  }

  // Roslyn LS 5.x, range lines 10-11 of ProductService.cs: it also indents line 12 and line 14.
  fun `test edits after the range go away`() {
    val document = DocumentImpl("a\nb\nc\nd\ne\n")
    val range = TextRange(document.getLineStartOffset(1), document.getLineEndOffset(2))
    val edits = listOf(insert(1, "  "), insert(2, "  "), insert(3, " "), insert(4, " "))
    val kept = ChangedRangesFormattingService.editsInRange(document, range, edits)
    assertEquals(listOf(1, 2), kept.map { it.range.start.line })
  }

  private fun insert(line: Int, text: String) = TextEdit(Range(Position(line, 0), Position(line, 0)), text)

  private fun edit(start: Int, end: Int, text: String) = TextEdit(Range(Position(0, start), Position(0, end)), text)

  private fun lines(file: PsiFile, first: Int, last: Int): TextRange {
    val document = PsiDocumentManager.getInstance(project).getDocument(file)!!
    return TextRange(document.getLineStartOffset(first), document.getLineEndOffset(last))
  }

  private fun reformatChangedText(file: PsiFile, ranges: List<TextRange>) {
    WriteCommandAction.runWriteCommandAction(project) {
      CodeStyleManager.getInstance(project).reformatText(file, ranges, true)
    }
    PsiDocumentManager.getInstance(project).commitAllDocuments()
  }
}
