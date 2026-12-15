package dev.restudio.core.lsp

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.Message
import org.eclipse.lsp4j.jsonrpc.messages.NotificationMessage
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.jsonrpc.messages.ResponseMessage

class LspDeclarationsTest : BasePlatformTestCase() {
  private val uri = "file:///p/a.go"

  fun `test a definition that contains the request position is a declaration`() {
    val declarations = LspDeclarations()
    val tracker = DefinitionTracker(declarations::record)
    // gopls gives the name itself. Phpactor gives the range of the whole method.
    send(tracker, request("1", uri, Position(17, 2)))
    send(tracker, response("1", Either.forLeft<List<Location>, Nothing>(listOf(Location(uri, Range(Position(17, 1), Position(17, 13)))))))
    assertEquals(setOf(Position(17, 2)), declarations.declarations("/p/a.go"))

    // A Cmd+click on a use goes to an other place. The use is no declaration.
    send(tracker, request("2", uri, Position(101, 9)))
    send(tracker, response("2", listOf(Location(uri, Range(Position(17, 1), Position(17, 13))))))
    assertEquals(setOf(Position(17, 2)), declarations.declarations("/p/a.go"))
  }

  fun `test the order of the requests and the answers has no effect`() {
    val declarations = LspDeclarations()
    val tracker = DefinitionTracker(declarations::record)
    val name = listOf(Location(uri, Range(Position(9, 33), Position(9, 39))))
    // The request of the click leaves before the requests of the moves before it. Each newer request cancels a move.
    send(tracker, request("1", uri, Position(9, 38)))
    send(tracker, request("2", uri, Position(9, 35)))
    send(tracker, request("3", uri, Position(9, 20)))
    send(tracker, response("2", null).apply { error = ResponseError(ResponseErrorCode.RequestCancelled, "cancelled", null) })
    send(tracker, response("1", name))
    assertEquals(setOf(Position(9, 38)), declarations.declarations("/p/a.go"))
    // The server can also finish an old request at a word before the name.
    send(tracker, response("3", listOf(Location("file:///p/b.go", Range(Position(0, 0), Position(0, 5))))))
    assertEquals(setOf(Position(9, 38)), declarations.declarations("/p/a.go"))
  }

  fun `test a change of the text removes the declarations of the file`() {
    val declarations = LspDeclarations()
    val tracker = DefinitionTracker(declarations::record)
    val other = "file:///p/b.go"
    for ((id, file) in listOf("1" to uri, "2" to other)) {
      send(tracker, request(id, file, Position(3, 6)))
      send(tracker, response(id, listOf(Location(file, Range(Position(3, 5), Position(3, 9))))))
    }
    send(tracker, request("3", uri, Position(3, 7)))
    send(tracker, NotificationMessage().apply {
      method = "textDocument/didChange"
      params = DidChangeTextDocumentParams(VersionedTextDocumentIdentifier(uri, 2), emptyList())
    })
    // This answer is for the text before the change.
    send(tracker, response("3", listOf(Location(uri, Range(Position(3, 5), Position(3, 9))))))
    assertEmpty(declarations.declarations("/p/a.go"))
    assertEquals(setOf(Position(3, 6)), declarations.declarations("/p/b.go"))
  }

  fun `test the name itself is no target, but a range with more lines stays`() {
    val tracker = DefinitionTracker { _, _ -> }
    fun resultOf(id: String, range: Range): Any? {
      send(tracker, request(id, uri, Position(6, 24)))
      return response(id, listOf(Location(uri, range))).also { send(tracker, it) }.result
    }
    assertNull(resultOf("1", Range(Position(6, 22), Position(6, 28))))
    assertNotNull(resultOf("2", Range(Position(6, 4), Position(9, 5))))
    assertNotNull(resultOf("3", Range(Position(2, 4), Position(2, 9))))
  }

  fun `test a definition in an other file or no definition is not a declaration`() {
    val declarations = LspDeclarations()
    val tracker = DefinitionTracker(declarations::record)
    send(tracker, request("1", uri, Position(1, 1)))
    send(tracker, response("1", listOf(Location("file:///p/b.go", Range(Position(0, 0), Position(5, 0))))))
    assertEmpty(declarations.declarations("/p/a.go"))
    send(tracker, request("2", uri, Position(1, 1)))
    send(tracker, response("2", null))
    assertEmpty(declarations.declarations("/p/a.go"))
    // A response to an other request changes nothing.
    send(tracker, response("3", listOf(Location(uri, Range(Position(1, 0), Position(1, 5))))))
    assertEmpty(declarations.declarations("/p/a.go"))
  }

  fun `test a filter that changes the URI for the server`() {
    val declarations = LspDeclarations()
    val tracker = DefinitionTracker(declarations::record)
    val message = request("1", "file:///p/a.php", Position(2, 3))
    val hostUri = tracker.hostUri(message)
    // The PHP Docker mode maps the URI to the container.
    (message.params as DefinitionParams).textDocument.uri = "file:///var/www/html/a.php"
    tracker.observe(message, hostUri)
    tracker.observe(response("1", listOf(Location("file:///var/www/html/a.php", Range(Position(2, 0), Position(4, 1))))), null)
    assertEquals(setOf(Position(2, 3)), declarations.declarations("/p/a.php"))
  }

  fun `test the provider gives the word at the declaration`() {
    val file = myFixture.configureByText("a.txt", "const (\n\tDisclosureTR = \"x\"\n)\nvar a = DisclosureTR\n")
    val declarations = LspDeclarations.getInstance(project)
    declarations.record(file.virtualFile.path, Position(1, 3))
    val provider = LspDeclarationProvider()
    val start = file.text.indexOf("DisclosureTR")
    val found = provider.getDeclarations(file, start + 4)
    assertEquals(1, found.size)
    assertEquals("DisclosureTR", found.single().rangeInDeclaringElement.substring(file.text))
    // The caret on the use is not on the declaration.
    assertEmpty(provider.getDeclarations(file, file.text.lastIndexOf("DisclosureTR") + 1))
    declarations.record(file.virtualFile.path, null)
    assertEmpty(provider.getDeclarations(file, start + 4))
  }

  private fun send(tracker: DefinitionTracker, message: Message) = tracker.observe(message, tracker.hostUri(message))

  private fun request(id: String, uri: String, position: Position) =
    RequestMessage().apply {
      this.id = id
      method = "textDocument/definition"
      params = DefinitionParams(TextDocumentIdentifier(uri), position)
    }

  private fun response(id: String, result: Any?) =
    ResponseMessage().apply {
      this.id = id
      this.result = result
    }
}
