package dev.restudio.php

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.core.lsp.RenameWarnings
import dev.restudio.core.lsp.ServerEdits
import dev.restudio.php.lsp.BladeUsages
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.json.MessageJsonHandler
import org.eclipse.lsp4j.jsonrpc.messages.Message
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage
import org.eclipse.lsp4j.jsonrpc.messages.ResponseMessage

/**
 * The Blade calls of a PHP rename. The recorded rename (`src/test/resources/rename/phpactor-is-solved.json`) is the
 * quality case php/rename-method-used-in-blade: Phpactor 2026.10.07 renames `Thread::isSolved()` in laravel.io and
 * changes only `app/Models/Thread.php`. The two templates use the lines of laravel.io.
 */
class BladeUsagesTest : BasePlatformTestCase() {
  override fun setUp() {
    super.setUp()
    // The declaration is on line 158 (LSP line 157), as in laravel.io.
    myFixture.addFileToProject("app/Models/Thread.php", "<?php\n".repeat(157) + "    public function isSolved(): bool\n    {\n    }\n")
    myFixture.addFileToProject(
      "resources/views/forum/threads/show.blade.php",
      "<div>\n                @if (! \$thread->isSolved() && \$thread->isAuthoredBy(Auth::user()))\n</div>\n",
    )
    myFixture.addFileToProject(
      "resources/views/components/threads/overview-summary.blade.php",
      "\n        @if (\$thread->isSolved())\n",
    )
    // Not a member use of isSolved: other words, plain text, and a template in vendor/.
    myFixture.addFileToProject("resources/views/other.blade.php", "isSolved {{ \$thread->isSolvedAt }} {{ \$a->notIsSolved() }}\n")
    myFixture.addFileToProject("vendor/acme/views/x.blade.php", "{{ \$thread->isSolved() }}\n")
    // Not a Blade template. Phpactor changes PHP files itself.
    myFixture.addFileToProject("app/Other.php", "<?php \$thread->isSolved();\n")
  }

  fun `test the Blade calls of the renamed method`() {
    val (_, params) = recorded()
    val warnings = BladeUsages(project, ::findFile).find(params)!!
    val places = warnings.places.map { it.uri.removePrefix(root()) + ":" + it.range.start.line + ":" + it.range.start.character + "-" + it.range.end.character }
    assertSameElements(
      places,
      "resources/views/forum/threads/show.blade.php:1:32-40",
      "resources/views/components/threads/overview-summary.blade.php:1:22-30",
    )
    assertEquals(PhpBundle.message("rename.blade.usages", "isSolved", 2), warnings.text)
  }

  fun `test the recorded rename waits in the preview with the Blade calls`() {
    val (edit, params) = recorded()
    val shown = mutableListOf<RenameWarnings?>()
    val received = mutableListOf<Message>()
    val edits = ServerEdits(
      isLibrary = { false },
      preview = { _, _, warnings, _ -> shown += warnings },
      notifyRejected = {},
      previewEnabled = { true },
      execute = { it.run() },
      warnings = BladeUsages(project, ::findFile)::find,
    )
    val toServer = edits.toServer {}
    val toClient = edits.toClient { received += it }
    toServer.consume(RequestMessage().apply { id = "1"; method = ServerEdits.RENAME; this.params = params })
    toClient.consume(ResponseMessage().apply { id = "1"; result = edit })
    assertTrue("The one file rename waits for the user", received.isEmpty())
    assertEquals(2, shown.single()!!.places.size)
  }

  fun `test no warnings when no template uses the name`() {
    myFixture.addFileToProject("app/Models/Reply.php", "<?php\n    public function markAsSpam(): void {}\n")
    val params = RenameParams(TextDocumentIdentifier(root() + "app/Models/Reply.php"), Position(1, 22), "spam")
    assertNull(BladeUsages(project, ::findFile).find(params))
  }

  fun `test the member pattern`() {
    val pattern = BladeUsages.memberPattern("uuid")
    assertTrue(pattern.containsMatchIn("{{ Str::uuid() }}"))
    assertTrue(pattern.containsMatchIn("\$a?->uuid"))
    assertTrue(pattern.containsMatchIn("\$a-> uuid"))
    assertFalse(pattern.containsMatchIn("Str::uuidv7()"))
    assertFalse(pattern.containsMatchIn("Str::UUID_KEY"))
    assertFalse(pattern.containsMatchIn("uuid()"))
    assertTrue(BladeUsages.memberPattern("count").containsMatchIn("Model::\$count"))
  }

  fun `test the identifier at a position`() {
    assertEquals("isSolved", BladeUsages.identifierAt("function isSolved()", 12))
    assertEquals("isSolved", BladeUsages.identifierAt("function isSolved()", 17))
    assertEquals("name", BladeUsages.identifierAt("private \$name;", 9))
    assertNull(BladeUsages.identifierAt("a ( b", 3))
  }

  private fun findFile(uri: String) = VirtualFileManager.getInstance().findFileByUrl(uri)

  private fun root(): String = myFixture.tempDirFixture.getFile(".")!!.url.trimEnd('/') + "/"

  private fun recorded(): Pair<WorkspaceEdit, RenameParams> {
    val text = javaClass.getResource("/rename/phpactor-is-solved.json")!!.readText().replace("\$ROOT/", root())
    val json = JsonParser.parseString(text).asJsonObject
    val gson = MessageJsonHandler(emptyMap()).gson
    return gson.fromJson(json.get("result"), WorkspaceEdit::class.java) to gson.fromJson(json.get("request") as JsonObject, RenameParams::class.java)
  }
}
