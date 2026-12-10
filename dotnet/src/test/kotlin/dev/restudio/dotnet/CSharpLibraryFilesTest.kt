package dev.restudio.dotnet

import com.intellij.openapi.fileEditor.impl.NonProjectFileWritingAccessExtension
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.dotnet.ide.DotnetLibraryWritingAccess
import dev.restudio.dotnet.lsp.CSharpLsClientFeatures
import dev.restudio.dotnet.lsp.CSharpMetadata
import dev.restudio.dotnet.lsp.CSharpMetadataFiles
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.InitializeParams
import java.util.concurrent.CompletableFuture

/**
 * The definitions of library symbols that `tools/lsp-probe` recorded: Roslyn LS gives a decompiled file in the temporary
 * directory (case `roslyn-library-navigation`), csharp-ls gives a `csharp:` URI (case `csharp-ls-library-metadata-uris`).
 */
class CSharpLibraryFilesTest : BasePlatformTestCase() {
  private val uri = "csharp:/work/testdata/dotnet/src/Shop.Application/Shop.Application.csproj/decompiled/System.Collections.Generic.List%601.cs"
  private val source = "using System.Collections.ObjectModel;\n\nnamespace System.Collections.Generic;\n\npublic class List<T> { }\n"

  fun `test a csharp URI opens a read-only file with the decompiled source`() {
    var requests = 0
    val files = CSharpMetadataFiles { requested ->
      requests++
      assertEquals(uri, requested)
      CompletableFuture.completedFuture(CSharpMetadata("Shop.Application", "System.Collections", "System.Collections.Generic.List`1", source))
    }
    val file = files.findFile(uri)!!
    assertEquals("System.Collections.Generic.List`1.cs", file.name)
    assertEquals(source, String(file.contentsToByteArray()))
    assertFalse(file.isWritable)
    assertEquals(uri, files.uriOf(file).toString())
    assertSame(file, files.findFile(uri))
    assertEquals(1, requests)
  }

  fun `test other URIs and empty answers give no file`() {
    val files = CSharpMetadataFiles { CompletableFuture.completedFuture(null) }
    assertNull(files.findFile("file:///tmp/List.cs"))
    assertNull(files.findFile(uri))
    assertNull(files.uriOf(myFixture.configureByText("A.cs", "").virtualFile))
  }

  fun `test a failed request gives no file`() {
    val files = CSharpMetadataFiles { CompletableFuture.failedFuture(IllegalStateException("no project")) }
    assertNull(files.findFile(uri))
  }

  fun `test csharp-ls gets the metadataUris capability`() {
    val params = InitializeParams().apply { capabilities = ClientCapabilities() }
    CSharpLsClientFeatures().initializeParams(params)
    assertEquals(mapOf("csharp" to mapOf("metadataUris" to true)), params.capabilities.experimental)
  }

  fun `test decompiled sources of Roslyn LS are protected`() {
    val decompiled = myFixture.addFileToProject(
      "T/MetadataAsSource/e1fd/DecompilationMetadataAsSourceFileProvider/3f7a/List.cs", "namespace System;\n",
    ).virtualFile
    val own = myFixture.addFileToProject("src/Shop.Application/ProductService.cs", "namespace Shop;\n").virtualFile
    val access = DotnetLibraryWritingAccess()
    assertTrue(access.isNotWritable(decompiled))
    assertFalse(access.isNotWritable(own))
    assertTrue(NonProjectFileWritingAccessExtension.EP_NAME.getExtensions(project).any { it is DotnetLibraryWritingAccess })
  }
}
