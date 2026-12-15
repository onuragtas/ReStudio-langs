package dev.restudio.core.lsp

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.DumbModeTestUtils
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.usages.UsageViewManager
import com.intellij.util.ui.UIUtil
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.WorkspaceEdit
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JButton

class UsageViewRenamePreviewTest : BasePlatformTestCase() {
  /** The IDE can update its index for a moment while the view opens. The rename does not need the index. */
  fun testTheRenameCanRunWhileTheIdeUpdatesItsIndex() {
    val file = myFixture.addFileToProject("price.txt", "total").virtualFile
    val edit = WorkspaceEdit(mapOf(file.url to listOf(TextEdit(Range(Position(0, 0), Position(0, 5)), "sum"))))
    val params = RenameParams(TextDocumentIdentifier(file.url), Position(0, 0), "sum")
    val answer = AtomicReference<WorkspaceEdit?>()
    DumbModeTestUtils.runInDumbModeSynchronously(project) {
      UsageViewRenamePreview(project, { "server" }, { file }).show(edit, params, null, answer::set)
      fun button() = UsageViewManager.getInstance(project).selectedUsageView?.let { view ->
        UIUtil.findComponentsOfType(view.component, JButton::class.java).firstOrNull { it.text == "Do Refactor" }
      }
      PlatformTestUtil.waitWithEventsDispatching("The view did not open", { button() != null }, 10)
      val view = UsageViewManager.getInstance(project).selectedUsageView!!
      try {
        PlatformTestUtil.waitWithEventsDispatching("The button stays off", { button()?.isEnabled == true }, 10)
        button()!!.doClick()
        PlatformTestUtil.waitWithEventsDispatching("The rename did not run", { answer.get() != null }, 10)
      }
      finally {
        Disposer.dispose(view)
      }
    }
  }
}
