package dev.restudio.core.lsp

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.core.CoreBundle
import org.eclipse.lsp4j.ApplyWorkspaceEditParams
import org.eclipse.lsp4j.ApplyWorkspaceEditResponse
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.RenameFile
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.TextDocumentEdit
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.MessageConsumer
import org.eclipse.lsp4j.jsonrpc.json.MessageJsonHandler
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.Message
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.jsonrpc.messages.ResponseMessage

/**
 * Replays the rename responses that `tools/lsp-probe` recorded (`src/test/resources/rename`). `$ROOT/` is the root of
 * the sample project of the case (`testdata/<language>`). The test puts the project files into the test project.
 *
 * - gopls-workspace: gopls v0.24 renames `greet.Hello` in the Go workspace (3 files).
 * - gopls-goroot: gopls renames `http.HandleFunc`. It also edits `server.go` and `doc.go` of GOROOT.
 * - phpactor-vendor: Phpactor 2026.10.07 renames the facade `Route`. It edits 6 Laravel files in `vendor/` and
 *   `routes/web.php`, and it renames the file `vendor/.../Facades/Route.php` to `vendor/.../Macroable/Facades/Router.php`.
 * - vtsls-react: vtsls renames `useState` (from `node_modules/react`) only in `App.tsx`.
 * - gopls-fmt-println: gopls renames `fmt.Println` in fzf (quality case go/rename-reject-stdlib). It edits 4 project
 *   files and 4 GOROOT files.
 * - phpactor-str-uuid: Phpactor renames `Str::uuid` in laravel.io (quality case php/rename-reject-vendor-method). It
 *   edits 10 project files and 18 files in `vendor/`, the declaration in `Str.php` too.
 */
class ServerEditsTest : BasePlatformTestCase() {
  private val previews = mutableListOf<Preview>()
  private val notified = mutableListOf<Set<String>>()
  private var previewEnabled = true
  private var warnings: RenameWarnings? = null

  private class Preview(val edit: WorkspaceEdit, val warnings: RenameWarnings?, val done: (WorkspaceEdit?) -> Unit)

  // The preview decision.

  fun `test a rename in one file applies at once`() {
    assertEquals(RenameDecision.APPLY, RenameDecision.of(setOf("a.go"), false, emptySet(), false, true))
  }

  fun `test a rename in more files gets a preview`() {
    assertEquals(RenameDecision.PREVIEW, RenameDecision.of(setOf("a.go", "b.go"), false, emptySet(), false, true))
  }

  fun `test a file operation gets a preview`() {
    assertEquals(RenameDecision.PREVIEW, RenameDecision.of(setOf("a.ts"), true, emptySet(), false, true))
  }

  fun `test a library file blocks the full rename`() {
    assertEquals(RenameDecision.BLOCK, RenameDecision.of(setOf("a.php", "vendor/b.php"), false, setOf("vendor/b.php"), false, true))
    assertEquals(RenameDecision.BLOCK, RenameDecision.of(setOf("vendor/b.php"), false, setOf("vendor/b.php"), false, true))
    assertEquals(RenameDecision.BLOCK, RenameDecision.of(setOf("a.php", "vendor/b.php"), false, setOf("vendor/b.php"), true, false))
  }

  fun `test warnings give a preview also for one file and with the preview off`() {
    assertEquals(RenameDecision.PREVIEW, RenameDecision.of(setOf("a.php"), false, emptySet(), true, true))
    assertEquals(RenameDecision.PREVIEW, RenameDecision.of(setOf("a.php"), false, emptySet(), true, false))
  }

  fun `test an empty edit goes to LSP4IJ`() {
    assertEquals(RenameDecision.APPLY, RenameDecision.of(emptySet(), false, emptySet(), false, true))
  }

  fun `test no preview when the user turned it off`() {
    assertEquals(RenameDecision.APPLY, RenameDecision.of(setOf("a.go", "b.go"), true, emptySet(), false, false))
  }

  // The package directories.

  fun `test package directories of each language`() {
    assertTrue(LibraryEdits.isPackagePath("file:///home/u/app/vendor/laravel/framework/src/Route.php"))
    assertTrue(LibraryEdits.isPackagePath("file:///home/u/go/pkg/mod/github.com/gorilla/mux@v1.8.1/mux.go"))
    assertTrue(LibraryEdits.isPackagePath("file:///home/u/go/pkg/mod/golang.org/x/net@v0.30.0/http2/server.go"))
    assertTrue(LibraryEdits.isPackagePath("file:///home/u/web/node_modules/@types/react/index.d.ts"))
    assertTrue(LibraryEdits.isPackagePath("file:///Users/u/.nuget/packages/newtonsoft.json/13.0.3/lib/net6.0/x.cs"))
    assertTrue(LibraryEdits.isPackagePath("""C:\Users\u\.nuget\packages\serilog\4.0.0\Log.cs"""))
  }

  fun `test project directories are not package directories`() {
    assertFalse(LibraryEdits.isPackagePath("file:///home/u/app/pkg/mod/handler.go"))
    assertFalse(LibraryEdits.isPackagePath("file:///home/u/app/internal/vendors/client.go"))
    assertFalse(LibraryEdits.isPackagePath("file:///home/u/web/src/node_modules.ts"))
  }

  // The recorded renames.

  fun `test go workspace rename gets a preview of the 3 files`() {
    addProject("api/cmd/server/main.go", "lib/greet/greet.go", "lib/greet/greet_test.go")
    val (edit, params) = recorded("gopls-workspace")
    val response = rename(edit, params)
    assertNull("The response waits for the user", response)
    val preview = previews.single()
    assertEquals(3, LibraryEdits.files(preview.edit).size)
    assertNull(preview.warnings)
    assertTrue(notified.isEmpty())
  }

  fun `test go rename that edits GOROOT is blocked`() {
    // The check can look for the recorded GOROOT files. They are on the computer of the recording only.
    VfsRootAccess.allowRootAccess(testRootDisposable, "/opt/homebrew")
    addProject("api/cmd/server/main.go")
    val (edit, params) = recorded("gopls-goroot")
    assertBlocked(rename(edit, params), 2, "server.go, doc.go")
    assertTrue(previews.isEmpty())
  }

  fun `test go rename of fmt Println is blocked`() {
    VfsRootAccess.allowRootAccess(testRootDisposable, "/opt/homebrew")
    addProject("main.go", "src/algo/algo.go", "src/options.go", "src/util/chars_test.go")
    val (edit, params) = recorded("gopls-fmt-println")
    assertEquals(8, LibraryEdits.files(edit).size)
    assertBlocked(rename(edit, params), 4, "testing.go, print.go, doc.go, …")
    assertTrue(previews.isEmpty())
  }

  fun `test go rename in the module cache is blocked`() {
    val edit = textEdit("file:///home/u/go/pkg/mod/github.com/gorilla/mux@v1.8.1/mux.go", "file:///home/u/go/pkg/mod/github.com/gorilla/mux@v1.8.1/route.go")
    assertBlocked(rename(edit, params("file:///home/u/go/pkg/mod/github.com/gorilla/mux@v1.8.1/mux.go")), 2, "mux.go, route.go")
    assertTrue(previews.isEmpty())
  }

  fun `test php rename that edits vendor is blocked`() {
    addProject("routes/web.php")
    val (edit, params) = recorded("phpactor-vendor")
    // 6 edited files and the new name of the renamed file.
    assertBlocked(rename(edit, params), 7, null)
    assertTrue(previews.isEmpty())
  }

  fun `test php rename of Str uuid is blocked and no project file changes`() {
    val project = listOf(
      "app/Http/Controllers/Forum/ThreadsController.php", "app/Http/Controllers/ReplyController.php",
      "app/Http/Controllers/Articles/ArticlesController.php", "tests/Integration/Models/ThreadTest.php",
      "tests/Integration/Jobs/CreateThreadTest.php", "tests/Integration/Jobs/ModerateForumContentTest.php",
      "tests/Integration/Jobs/ReviewArticleTest.php", "tests/Integration/Jobs/CreateReplyTest.php",
      "tests/Integration/Jobs/CreateArticleTest.php", "tests/Feature/SubscriptionsTest.php",
    )
    addProject(*project.toTypedArray())
    val (edit, params) = recorded("phpactor-str-uuid")
    assertEquals(28, LibraryEdits.files(edit).size)
    val response = rename(edit, params)!!
    assertBlocked(response, 18, "Str.php, Task.php, FileUploadStateCast.php, …")
    // LSP4IJ gets no edit, so the 10 project files do not change.
    assertNull(response.result)
    assertTrue(previews.isEmpty())
  }

  fun `test typescript rename in one file applies at once`() {
    addProject("src/App.tsx")
    val (edit, params) = recorded("vtsls-react")
    val response = rename(edit, params)!!
    assertSame(edit, response.result)
    assertEquals(listOf(root() + "src/App.tsx"), LibraryEdits.files(edit).toList())
    assertTrue(previews.isEmpty())
  }

  fun `test typescript rename that edits node_modules is blocked`() {
    addProject("src/App.tsx")
    val edit = textEdit(root() + "src/App.tsx", "file:///home/u/web/node_modules/@types/react/index.d.ts")
    assertBlocked(rename(edit, params(root() + "src/App.tsx")), 1, "index.d.ts")
    assertTrue(previews.isEmpty())
  }

  // The warnings.

  fun `test warnings give a preview of a one file rename`() {
    addProject("src/App.tsx")
    val place = Location(root() + "src/view.html", range())
    warnings = RenameWarnings("not changed", listOf(place))
    val (edit, params) = recorded("vtsls-react")
    assertNull("The response waits for the user", rename(edit, params))
    assertEquals(listOf(place), previews.single().warnings!!.places)
  }

  fun `test no warnings and no preview for a blocked rename`() {
    addProject("src/App.tsx")
    warnings = RenameWarnings("not changed", listOf(Location(root() + "src/view.html", range())))
    val edit = textEdit(root() + "src/App.tsx", "file:///home/u/web/node_modules/@types/react/index.d.ts")
    assertBlocked(rename(edit, params(root() + "src/App.tsx")), 1, "index.d.ts")
    assertTrue(previews.isEmpty())
  }

  fun `test empty warnings do not give a preview`() {
    addProject("src/App.tsx")
    warnings = RenameWarnings("not changed", emptyList())
    val (edit, params) = recorded("vtsls-react")
    assertSame(edit, rename(edit, params)!!.result)
  }

  fun `test a file outside the project content is a library file`() {
    addProject("src/App.tsx")
    val io = FileUtil.createTempFile("outside", ".ts", true)
    val outside = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(io)!!
    val check = ProjectLibraryCheck(project, ::findFile)
    assertFalse(check(root() + "src/App.tsx"))
    assertFalse("A new file in a project directory", check(root() + "src/New.tsx"))
    assertTrue(check(outside.url))
    assertTrue("A file that the IDE cannot find", check("file:///no/such/dir/lib.go"))
  }

  // The answer of the user.

  fun `test the user accepts the preview`() {
    addProject("api/cmd/server/main.go", "lib/greet/greet.go", "lib/greet/greet_test.go")
    val (edit, _) = recorded("gopls-workspace")
    val received = mutableListOf<Message>()
    val (_, toClient) = edits(received)
    toClient.consume(response("1", edit))
    previews.single().done(edit)
    assertSame(edit, (received.single() as ResponseMessage).result)
  }

  fun `test the user cancels the preview`() {
    addProject("api/cmd/server/main.go", "lib/greet/greet.go", "lib/greet/greet_test.go")
    val (edit, params) = recorded("gopls-workspace")
    val response = rename(edit, params)
    assertNull(response)
    previews.single().done(null)
    val cancelled = lastResponse!!
    assertNull(cancelled.result)
    assertEquals(ResponseErrorCode.RequestCancelled.value, cancelled.error.code)
  }

  fun `test the excluded usages are not applied`() {
    val (edit, _) = recorded("phpactor-vendor")
    val parts = EditParts.of(edit)
    // 19 text edits and the file rename.
    assertEquals(20, parts.size)
    val routeFile = parts.filter { it.uri.endsWith("Route.php") }
    assertEquals(3, routeFile.size)
    EditParts.remove(edit, routeFile)
    assertEquals(17, EditParts.of(edit).size)
    assertFalse(LibraryEdits.files(edit).any { it.endsWith("Route.php") || it.endsWith("Router.php") })
  }

  fun `test an excluded file rename is not applied`() {
    val rename = RenameFile("file:///p/a.ts", "file:///p/b.ts")
    val edit = WorkspaceEdit(listOf(Either.forRight(rename), Either.forLeft(TextDocumentEdit(VersionedTextDocumentIdentifier("file:///p/c.ts", 1), listOf(Either.forLeft(TextEdit(range(), "b")))))))
    EditParts.remove(edit, EditParts.of(edit).filterIsInstance<EditPart.Operation>())
    assertEquals(listOf("file:///p/c.ts"), LibraryEdits.files(edit).toList())
    assertFalse(LibraryEdits.hasResourceOperations(edit))
  }

  // The other messages.

  fun `test applyEdit with library edits is rejected`() {
    addProject("routes/web.php")
    val (edit, _) = recorded("phpactor-vendor")
    val received = mutableListOf<Message>()
    val toServerMessages = mutableListOf<Message>()
    val (_, toClient) = edits(received, toServerMessages)
    toClient.consume(RequestMessage().apply { id = "9"; method = ServerEdits.APPLY_EDIT; params = ApplyWorkspaceEditParams(edit) })
    assertTrue("LSP4IJ does not get the request", received.isEmpty())
    val answer = toServerMessages.single() as ResponseMessage
    assertEquals("9", answer.id)
    val result = answer.result as ApplyWorkspaceEditResponse
    assertFalse(result.isApplied)
    assertTrue(result.failureReason.isNotEmpty())
    assertEquals(7, notified.single().size)
    assertTrue(previews.isEmpty())
  }

  fun `test applyEdit of project files goes to LSP4IJ`() {
    addProject("routes/web.php")
    val edit = textEdit(root() + "routes/web.php")
    val received = mutableListOf<Message>()
    val (_, toClient) = edits(received)
    val request = RequestMessage().apply { id = "9"; method = ServerEdits.APPLY_EDIT; params = ApplyWorkspaceEditParams(edit) }
    toClient.consume(request)
    assertSame(request, received.single())
    assertTrue(notified.isEmpty())
  }

  fun `test the rename requests of PrepareRenameReasons are not held`() {
    val received = mutableListOf<Message>()
    val (toServer, toClient) = edits(received)
    val probeId = PrepareRenameReasons.PROBE_ID_PREFIX + "4"
    toServer.consume(RequestMessage().apply { id = probeId; method = ServerEdits.RENAME; params = params("file:///p/a.go") })
    val response = response(probeId, textEdit("file:///p/a.go", "file:///p/b.go"))
    toClient.consume(response)
    assertSame(response, received.last())
    assertTrue(previews.isEmpty())
  }

  fun `test a failed check gives the response as it is`() {
    val received = mutableListOf<Message>()
    val edits = ServerEdits({ throw IllegalStateException("index") }, { _, _, _, _ -> }, {}, { true }, { it.run() })
    val toServer = edits.toServer {}
    val toClient = edits.toClient { received += it }
    toServer.consume(RequestMessage().apply { id = "3"; method = ServerEdits.RENAME; params = params("file:///p/a.go") })
    val response = response("3", textEdit("file:///p/a.go"))
    toClient.consume(response)
    assertSame(response, received.single())
  }

  // Helpers.

  private var lastResponse: ResponseMessage? = null

  /** Sends the rename request and the response. Returns the response that LSP4IJ gets now, or `null`. */
  private fun rename(edit: WorkspaceEdit, params: RenameParams): ResponseMessage? {
    val received = mutableListOf<Message>()
    val (toServer, toClient) = edits(received)
    toServer.consume(RequestMessage().apply { id = "1"; method = ServerEdits.RENAME; this.params = params })
    received.clear()
    toClient.consume(response("1", edit))
    return received.singleOrNull() as ResponseMessage?
  }

  private fun edits(received: MutableList<Message>, toServerMessages: MutableList<Message> = received): Pair<MessageConsumer, MessageConsumer> {
    val edits = ServerEdits(
      isLibrary = ProjectLibraryCheck(project, ::findFile),
      preview = { edit, _, warnings, done -> previews += Preview(edit, warnings, done) },
      notifyRejected = { notified += it },
      previewEnabled = { previewEnabled },
      execute = { it.run() },
      warnings = { warnings },
    )
    val toServer = edits.toServer { toServerMessages += it }
    val toClient = edits.toClient { message ->
      received += message
      if (message is ResponseMessage) lastResponse = message
    }
    toServer.consume(RequestMessage().apply { id = "1"; method = ServerEdits.RENAME; params = params(root() + "x") })
    received.clear()
    toServerMessages.clear()
    return toServer to toClient
  }

  /** The rename gives an error with the count of library files and their names ([names] `null`: any names). */
  private fun assertBlocked(response: ResponseMessage?, count: Int, names: String?) {
    assertNotNull("The block answers at once", response)
    assertNull(response!!.result)
    assertEquals(ResponseErrorCode.RequestFailed.value, response.error.code)
    if (names != null) assertEquals(CoreBundle.message("lsp.rename.library", count, names), response.error.message)
    else assertTrue(response.error.message, response.error.message.startsWith(CoreBundle.message("lsp.rename.library", count, "").substringBefore(": ")))
  }

  private fun findFile(uri: String) = VirtualFileManager.getInstance().findFileByUrl(uri)

  private fun root(): String = myFixture.tempDirFixture.getFile(".")!!.url.trimEnd('/') + "/"

  private fun addProject(vararg paths: String) {
    paths.forEach { myFixture.addFileToProject(it, "x\n") }
  }

  /** Reads a recorded case. It puts the URI of the test project in place of `$ROOT/`. */
  private fun recorded(case: String): Pair<WorkspaceEdit, RenameParams> {
    val text = javaClass.getResource("/rename/$case.json")!!.readText().replace("\$ROOT/", root())
    val json = JsonParser.parseString(text).asJsonObject
    val gson = MessageJsonHandler(emptyMap()).gson
    return gson.fromJson(json.get("result"), WorkspaceEdit::class.java) to gson.fromJson(json.get("request") as JsonObject, RenameParams::class.java)
  }

  private fun response(id: String, edit: WorkspaceEdit) = ResponseMessage().apply { this.id = id; result = edit }

  private fun params(uri: String) = RenameParams(TextDocumentIdentifier(uri), Position(0, 0), "renamed")

  private fun range() = Range(Position(0, 0), Position(0, 1))

  private fun textEdit(vararg uris: String) = WorkspaceEdit(uris.associateWith { listOf(TextEdit(range(), "renamed")) })
}
