package dev.restudio.dotnet

import dev.restudio.dotnet.lsp.TypeFileRename
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.RenameFile
import org.eclipse.lsp4j.ResourceOperation
import org.eclipse.lsp4j.TextDocumentEdit
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.WorkspaceEdit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Roslyn LS 5.13 sends the `textDocument/rename` result as `documentChanges`: one text document edit with the version
 * `null` for each file, and no `RenameFile` (LSP probe, case roslyn-rename-type). Other servers send a `changes` map.
 */
class TypeFileRenameTest {
  private val product = "file:///shop/src/Shop.Domain/Product.cs"
  private val service = "file:///shop/src/Shop.Application/ProductService.cs"
  private val productText = """
    namespace Shop.Domain;

    public record Product(string Name, decimal Price)
    {
        public decimal PriceWithTax(decimal rate) => Price * (1 + rate);
    }
  """.trimIndent()
  private val serviceText = "using Shop.Domain;\n\npublic class ProductService\n{\n    private readonly List<Product> _products = [];\n}\n"
  private val texts = mapOf(product to productText, service to serviceText)

  private fun edit(line: Int, start: Int, end: Int, text: String) = TextEdit(Range(Position(line, start), Position(line, end)), text)

  private fun rename(edit: WorkspaceEdit, newName: String, existing: Set<String> = emptySet()) =
    TypeFileRename.addFileRenames(edit, newName, texts::get, existing::contains)

  @Test
  fun `a rename of the type of the file renames the file after the text edits`() {
    val edit = WorkspaceEdit(mapOf(product to listOf(edit(2, 14, 21, "Item")), service to listOf(edit(4, 26, 33, "Item"))))

    val renames = rename(edit, "Item")

    assertEquals(listOf(product to "file:///shop/src/Shop.Domain/Item.cs"), renames.map { it.oldUri to it.newUri })
    assertNull(edit.changes)
    val changes = edit.documentChanges
    assertEquals(3, changes.size)
    assertEquals(setOf(product, service), changes.take(2).map { it.left.textDocument.uri }.toSet())
    assertEquals("Item", changes[0].left.edits.single().left.newText)
    assertTrue(changes.last().right is RenameFile)
  }

  @Test
  fun `the document changes of Roslyn LS get the file rename at the end`() {
    val recorded = WorkspaceEdit(listOf(product to edit(2, 14, 21, "Item"), service to edit(4, 26, 33, "Item")).map { (uri, e) ->
      Either.forLeft<TextDocumentEdit, ResourceOperation>(TextDocumentEdit(VersionedTextDocumentIdentifier(uri, null), listOf(Either.forLeft(e))))
    })

    assertEquals(1, rename(recorded, "Item").size)

    assertEquals(3, recorded.documentChanges.size)
    val renameFile = recorded.documentChanges.last().right as RenameFile
    assertEquals("file:///shop/src/Shop.Domain/Item.cs", renameFile.newUri)
    assertEquals(false, renameFile.options.overwrite)
  }

  @Test
  fun `a rename of another symbol keeps the file name`() {
    val edit = WorkspaceEdit(mapOf(product to listOf(edit(4, 19, 31, "WithTax"))))
    assertEquals(emptyList<RenameFile>(), rename(edit, "WithTax"))
    assertEquals(1, edit.changes.size)
  }

  @Test
  fun `a type in a file with another name keeps the file name`() {
    val services = "file:///shop/src/Shop.Application/Services.cs"
    val edit = WorkspaceEdit(mapOf(services to listOf(edit(2, 13, 27, "Catalog"))))
    assertEquals(emptyList<RenameFile>(), TypeFileRename.addFileRenames(edit, "Catalog", { serviceText }, { false }))
  }

  @Test
  fun `an existing file with the new name stops the rename`() {
    val edit = WorkspaceEdit(mapOf(product to listOf(edit(2, 14, 21, "Item"))))
    assertEquals(emptyList<RenameFile>(), rename(edit, "Item", setOf("file:///shop/src/Shop.Domain/Item.cs")))
  }

  @Test
  fun `a name that is not an identifier stops the rename`() {
    assertEquals(emptyList<RenameFile>(), rename(WorkspaceEdit(mapOf(product to listOf(edit(2, 14, 21, "@class")))), "@class"))
    assertEquals(emptyList<RenameFile>(), rename(WorkspaceEdit(mapOf(product to listOf(edit(2, 14, 21, "Shop.Item")))), "Shop.Item"))
  }

  @Test
  fun `document changes also get the file rename`() {
    val edit = WorkspaceEdit(mapOf(product to listOf(edit(2, 14, 21, "Item"))))
    rename(edit, "Item")
    val again = WorkspaceEdit(edit.documentChanges.take(1))
    assertEquals(1, rename(again, "Item").size)
    assertEquals(2, again.documentChanges.size)
  }

  @Test
  fun `a generic class, a struct and a delegate are type declarations`() {
    val uri = "file:///shop/Box.cs"
    for (text in listOf("public sealed class Box<T> { }", "readonly record struct Box(int A);", "public delegate Task<int> Box(string text);")) {
      val start = text.indexOf("Box")
      val edit = WorkspaceEdit(mapOf(uri to listOf(edit(0, start, start + 3, "Crate"))))
      val renames = TypeFileRename.addFileRenames(edit, "Crate", { text }, { false })
      assertEquals(text, listOf("file:///shop/Crate.cs"), renames.map { it.newUri })
    }
  }
}
