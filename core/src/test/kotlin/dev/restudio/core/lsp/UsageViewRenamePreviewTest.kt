package dev.restudio.core.lsp

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.DumbModeTestUtils
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.usages.UsageViewManager
import com.intellij.util.ui.UIUtil
import dev.restudio.core.CoreBundle
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.WorkspaceEdit
import java.util.concurrent.CompletableFuture
import javax.swing.JButton

class UsageViewRenamePreviewTest : BasePlatformTestCase() {
  /** The IDE can update its index for a moment while the view opens. The rename does not need the index. */
  fun testTheRenameCanRunWhileTheIdeUpdatesItsIndex() {
    DumbModeTestUtils.runInDumbModeSynchronously(project) { assertNotNull(rename {}) }
  }

  fun testAChangeOfAnotherFileDoesNotStopTheRename() {
    assertNotNull(rename { myFixture.addFileToProject("settings.txt", "new") })
  }

  fun testAChangeOfTheFileStopsTheRename() {
    var message: String? = null
    TestDialogManager.setTestDialog { text -> message = text; Messages.OK }
    try {
      val answer = rename { file ->
        WriteCommandAction.runWriteCommandAction(project) { FileDocumentManager.getInstance().getDocument(file)!!.insertString(0, "a ") }
      }
      assertNull(answer)
      assertEquals(CoreBundle.message("lsp.rename.preview.changed"), message)
    }
    finally {
      TestDialogManager.setTestDialog(TestDialog.DEFAULT)
    }
  }

  /** Opens the preview, does the [change], and clicks "Do Refactor". Returns the edit, or null when the rename is cancelled. */
  private fun rename(change: (VirtualFile) -> Unit): WorkspaceEdit? {
    val file = myFixture.addFileToProject("price.txt", "total").virtualFile
    val edit = WorkspaceEdit(mapOf(file.url to listOf(TextEdit(Range(Position(0, 0), Position(0, 5)), "sum"))))
    val params = RenameParams(TextDocumentIdentifier(file.url), Position(0, 0), "sum")
    val answer = CompletableFuture<WorkspaceEdit?>()
    UsageViewRenamePreview(project, { "server" }, { file }).show(edit, params, null) { answer.complete(it) }
    fun view() = UsageViewManager.getInstance(project).selectedUsageView
    fun button() = view()?.let { view ->
      UIUtil.findComponentsOfType(view.component, JButton::class.java).firstOrNull { it.text == CoreBundle.message("lsp.rename.preview.apply") }
    }
    PlatformTestUtil.waitWithEventsDispatching("The view did not open", { button() != null }, 10)
    val view = view()!!
    try {
      PlatformTestUtil.waitWithEventsDispatching("The button stays off", { button()?.isEnabled == true }, 10)
      change(file)
      PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
      button()!!.doClick()
      PlatformTestUtil.waitWithEventsDispatching("The rename has no answer", { answer.isDone }, 10)
      return answer.get()
    }
    finally {
      Disposer.dispose(view)
    }
  }
}
