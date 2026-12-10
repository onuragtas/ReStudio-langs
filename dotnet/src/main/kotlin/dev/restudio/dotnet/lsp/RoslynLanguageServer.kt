package dev.restudio.dotnet.lsp

import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.jsonrpc.services.JsonNotification
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest
import org.eclipse.lsp4j.services.LanguageServer
import java.util.concurrent.CompletableFuture

/**
 * The Roslyn LS messages outside the LSP standard.
 *
 * Roslyn LS loads no project by itself. Without one of these notifications each file stays a "misc file",
 * and no feature works. The LSP probe recorded this (see the plan, phase 0).
 */
interface RoslynLanguageServer : LanguageServer {
  @JsonNotification("solution/open")
  fun openSolution(params: SolutionOpenParams)

  @JsonNotification("project/open")
  fun openProjects(params: ProjectOpenParams)

  /** csharp-ls only: the decompiled source of a `csharp:/…/decompiled/….cs` URI ([CSharpMetadataFiles]). */
  @JsonRequest("csharp/metadata")
  fun metadata(params: CSharpMetadataParams): CompletableFuture<CSharpMetadata?>
}

/** The parameters of `csharp/metadata`. */
data class CSharpMetadataParams(val textDocument: TextDocumentIdentifier)

/** The result of `csharp/metadata`. [source] is the decompiled C# code of the type [symbolName]. */
data class CSharpMetadata(val projectName: String?, val assemblyName: String?, val symbolName: String?, val source: String?)

/** [solution] is the URI of a `.sln` or `.slnx` file. */
data class SolutionOpenParams(val solution: String)

/** [projects] are the URIs of `.csproj` files. */
data class ProjectOpenParams(val projects: List<String>)
