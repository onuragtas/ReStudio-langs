package dev.restudio.data

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.ai.AiEditCodeAction
import dev.restudio.data.ai.AiInlineEdit
import dev.restudio.data.ai.agent.AgentPrompt
import dev.restudio.data.ai.agent.AgentReviewChangesAction
import dev.restudio.data.ai.agent.AgentSendAction
import dev.restudio.data.ai.agent.AgentSnippet
import java.nio.file.Path

/** The "AI Actions" menu, "Edit Code with AI" and "Send to AI Agent" from a console, without a real AI service. */
class AiActionsTest : BasePlatformTestCase() {
  fun `test the tasks of the AI Actions menu`() {
    val selection = AgentPrompt.target("Main.kt", 3, 9)
    assertEquals("the selected code in Main.kt (lines 3-9)", selection)
    assertEquals("the file Main.kt", AgentPrompt.target("Main.kt", null, null))
    for (prompt in AgentPrompt.entries) assertTrue(prompt.task(selection).contains(selection))
    assertTrue(AgentPrompt.EXPLAIN.task(selection).contains("Do not change files"))
    assertTrue(AgentPrompt.PROBLEMS.task(selection).contains("Do not change files"))
    assertTrue(AgentPrompt.TESTS.task(selection).contains("existing tests"))
    assertTrue(AgentPrompt.DOCS.task(selection).contains("Change only the comments"))
    assertTrue(AgentPrompt.REFACTOR.task(selection).contains("Keep the behavior"))
  }

  fun `test the actions are in the editor menu`() {
    val manager = ActionManager.getInstance()
    val group = manager.getAction("ReStudio.Ai.Actions") as DefaultActionGroup
    assertEquals("AI Actions", group.templatePresentation.text)
    val ids = group.getChildActionsOrStubs().mapNotNull { manager.getId(it) }
    assertEquals(listOf("ReStudio.Ai.EditCode", "ReStudio.Agent.Explain", "ReStudio.Agent.FindProblems", "ReStudio.Agent.Refactor",
                        "ReStudio.Agent.WriteTests", "ReStudio.Agent.WriteDocs"), ids)
    assertInstanceOf(manager.getAction("ReStudio.Ai.EditCode"), AiEditCodeAction::class.java)
    for (id in ids) assertFalse(id, manager.getAction(id).templatePresentation.text.isNullOrBlank())
    val editorMenu = manager.getAction("EditorPopupMenu") as DefaultActionGroup
    assertTrue(editorMenu.getChildActionsOrStubs().any { manager.getId(it) == "ReStudio.Ai.Actions" })
    for (group in listOf("ConsoleEditorPopupMenu", "RunTab.TopToolbar.More")) {
      assertTrue(group, (manager.getAction(group) as DefaultActionGroup).getChildActionsOrStubs().any { manager.getId(it) == "ReStudio.Agent.Send" })
    }
  }

  fun `test the review task and its menus`() {
    val some = AgentReviewChangesAction.task(listOf("src/A.kt", "README.md"))
    assertTrue(some.contains("the uncommitted changes in src/A.kt, README.md. Call get_changes with each path"))
    assertTrue(some.contains("Do not change files."))
    val all = AgentReviewChangesAction.task(emptyList())
    assertTrue(all.contains("Call get_changes once without a path"))
    assertEquals(all, AgentReviewChangesAction.task((1..AgentReviewChangesAction.MAX_FILES + 1).map { "f$it.kt" }))
    val manager = ActionManager.getInstance()
    for (group in listOf("ChangesViewPopupMenu", "Vcs.MessageActionGroup")) {
      assertTrue(group, (manager.getAction(group) as DefaultActionGroup).getChildActionsOrStubs().any { manager.getId(it) == "ReStudio.Agent.ReviewChanges" })
    }
    assertEquals("Review Changes with AI Agent", manager.getAction("ReStudio.Agent.ReviewChanges").templatePresentation.text)
  }

  fun `test the shortcut of Edit Code with AI`() {
    val keymap = KeymapManager.getInstance().activeKeymap
    val shortcuts = keymap.getShortcuts("ReStudio.Ai.EditCode").map { it.toString() }
    assertTrue(shortcuts.toString(), shortcuts.any { "BACK_SLASH" in it || "\\" in it || "BACK SLASH" in it.uppercase() })
  }

  fun `test a console text for the agent`() {
    assertEquals("the error", AgentSendAction.consoleText("the error", "a\nb\nthe error\n"))
    val all = (1..500).joinToString("\n") { "line $it" } + "\n\n"
    val last = AgentSendAction.consoleText(null, all).lines()
    assertEquals(AgentSendAction.CONSOLE_LINES, last.size)
    assertEquals("line 301", last.first())
    assertEquals("line 500", last.last())
    val long = (1..100).joinToString("\n") { "x".repeat(1000) + it }
    val cut = AgentSendAction.consoleText(long, "")
    assertTrue(cut.length <= AgentSendAction.CONSOLE_CHARS)
    assertTrue(cut.startsWith("x"))
    assertTrue(cut.endsWith("100"))
  }

  fun `test a text without a file in the message of the agent`() {
    val message = AgentSnippet.message("Why did it fail?", listOf(
      AgentSnippet(null, 0, 0, "Exception in thread main", "Console: Greeting"),
      AgentSnippet(Path.of("/p/Main.kt"), 2, 3, "fun main() {}"),
    ))
    assertTrue(message.contains("Text from Console: Greeting:\n```\nException in thread main\n```"))
    assertTrue(message.contains("Selected code from /p/Main.kt, lines 2-3:"))
    assertEquals("Console: Greeting", AgentSnippet(null, 0, 0, "x", "Console: Greeting").label)
    assertEquals("Main.kt:2-3", AgentSnippet(Path.of("/p/Main.kt"), 2, 3, "x").label)
  }

  fun `test the context and the prompt of an edit`() {
    val text = "package a\n\nfun one() = 1\n\nfun two() = 2\n"
    val start = text.indexOf("fun one")
    val end = text.indexOf("\n\nfun two") + 1
    val context = AiInlineEdit.context("A.kt", "Kotlin", text, start, end)
    assertEquals("package a\n\n", context.before)
    assertEquals("fun one() = 1\n", context.code)
    assertEquals("\nfun two() = 2\n", context.after)
    val request = AiInlineEdit.request(context, " Return 10. ")
    assertTrue(request.system.contains("one fenced code block"))
    assertTrue(request.user.contains("The file is A.kt (Kotlin)."))
    assertTrue(request.user.contains("The marked part:\n```\nfun one() = 1\n```"))
    assertTrue(request.user.endsWith("The task: Return 10."))

    val insert = AiInlineEdit.request(AiInlineEdit.context("A.kt", "Kotlin", text, start, start), "Add a function")
    assertTrue(insert.user.contains("The marked part is empty: the caret is here."))
  }

  fun `test the context is cut at whole lines`() {
    val lines = (1..2000).joinToString("\n") { "line $it" }
    val start = lines.indexOf("line 1000\n")
    val end = start + "line 1000\n".length
    val context = AiInlineEdit.context("a.txt", "text", lines, start, end)
    assertTrue(context.before.length <= AiInlineEdit.MAX_BEFORE)
    assertTrue(context.before.startsWith("line "))
    assertTrue(context.before.endsWith("line 999\n"))
    assertEquals("line 1000\n", context.code)
    assertTrue(context.after.length <= AiInlineEdit.MAX_AFTER)
    assertTrue(context.after.startsWith("line 1001\n"))
    assertFalse(context.after.endsWith("\n"))
  }

  fun `test the code in the answer of an edit`() {
    val answer = "<think>The user wants 10.</think>Here is the code:\n```kotlin\n\n    fun one() = 10   \n    // done\n\n```\nThe end."
    assertEquals("    fun one() = 10\n    // done\n", AiInlineEdit.result(answer, "fun one() = 1\n"))
    assertEquals("    fun one() = 10\n    // done", AiInlineEdit.result(answer, "fun one() = 1"))
    assertEquals("val x = 1", AiInlineEdit.result("val x = 1\n", ""))
    assertEquals("val y = 2", AiInlineEdit.result("```\nval y = 2", ""))
    assertEquals("", AiInlineEdit.result("<think>nothing</think>\n\n", ""))
  }

  fun `test an edit goes into the file and undo takes it back`() {
    myFixture.configureByText("A.kt", "fun one() = 1\nfun two() = 2\n")
    val document = myFixture.editor.document
    val range = document.createRangeMarker(0, "fun one() = 1\n".length)
    val stamp = document.modificationStamp
    assertEquals("fun one() = 10\nfun two() = 2\n", AiInlineEdit.preview(document.charsSequence, range, "fun one() = 10\n"))
    assertTrue(AiInlineEdit.apply(project, document, range, stamp, "fun one() = 10\n"))
    assertEquals("fun one() = 10\nfun two() = 2\n", document.text)
    val editor = FileEditorManager.getInstance(project).getSelectedEditor(myFixture.file.virtualFile) as TextEditor
    UndoManager.getInstance(project).undo(editor)
    assertEquals("fun one() = 1\nfun two() = 2\n", document.text)
  }

  fun `test an edit does not go into a file that changed`() {
    myFixture.configureByText("A.kt", "fun one() = 1\n")
    val document = myFixture.editor.document
    val range = document.createRangeMarker(0, document.textLength)
    val stamp = document.modificationStamp
    WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "// typed\n") }
    assertFalse(AiInlineEdit.apply(project, document, range, stamp, "fun one() = 10\n"))
    assertEquals("// typed\nfun one() = 1\n", document.text)
  }
}
