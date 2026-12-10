package dev.restudio.dotnet.lsp

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.util.ProgressIndicatorUtils
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import dev.restudio.core.lsp.TracingClientFeatures
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Opens the decompiled sources of csharp-ls.
 *
 * When the client sets the experimental capability `csharp.metadataUris`, csharp-ls gives the definition of a library
 * symbol as `csharp:/<project>.csproj/decompiled/System.Collections.Generic.List%601.cs` (LSP probe, case
 * `csharp-ls-library-metadata-uris`). The `csharp/metadata` request gives the source of this URI. Without the
 * capability, csharp-ls gives no definition for a library symbol (case `csharp-ls-library`).
 *
 * LSP4IJ opens only `file:` URIs. This class makes a read-only [LightVirtualFile] for each `csharp:` URI and keeps it,
 * so a second definition opens the same editor. It also gives the URI of the file back to LSP4IJ.
 *
 * [fetch] sends `csharp/metadata` for a URI.
 */
class CSharpMetadataFiles(private val fetch: (String) -> CompletableFuture<CSharpMetadata?>?) {
  private val files = ConcurrentHashMap<String, VirtualFile>()

  /** The file of a `csharp:` [uri], or null for other URIs and when the server gives no source. */
  fun findFile(uri: String): VirtualFile? {
    if (!uri.startsWith(SCHEME)) return null
    files[uri]?.let { return it }
    val source = load(uri) ?: return null
    return files.computeIfAbsent(uri) { create(uri, source) }
  }

  /** The `csharp:` URI of a file that [findFile] made, or null for other files. */
  fun uriOf(file: VirtualFile): URI? = file.getUserData(URI_KEY)?.let(URI::create)

  private fun load(uri: String): String? {
    val future = fetch(uri)?.orTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS) ?: return null
    return try {
      ProgressIndicatorUtils.awaitWithCheckCanceled(future)?.source
    } catch (e: ProcessCanceledException) {
      throw e
    } catch (e: Exception) {
      LOG.debug("csharp/metadata failed for $uri", e)
      null
    }
  }

  private fun create(uri: String, source: String): VirtualFile {
    val name = fileName(uri)
    return LightVirtualFile(name, FileTypeManager.getInstance().getFileTypeByFileName(name), source).apply {
      isWritable = false
      putUserData(URI_KEY, uri)
    }
  }

  companion object {
    private val LOG = logger<CSharpMetadataFiles>()

    /** The URI scheme of the decompiled sources of csharp-ls. */
    const val SCHEME: String = "csharp:"

    private const val TIMEOUT_SECONDS = 20L

    private val URI_KEY = Key.create<String>("restudio.csharpMetadataUri")

    /** The decoded last segment of [uri], for example "System.Collections.Generic.List`1.cs". */
    fun fileName(uri: String): String = URI.create(uri).path.substringAfterLast("/")
  }
}

/**
 * The client features of csharp-ls. They ask for `csharp:` URIs for library symbols and open them with
 * [CSharpMetadataFiles].
 */
class CSharpLsClientFeatures : TracingClientFeatures() {
  private val metadataFiles = CSharpMetadataFiles { uri ->
    (languageServer as? RoslynLanguageServer)?.metadata(CSharpMetadataParams(TextDocumentIdentifier(uri)))
  }

  override fun initializeParams(initializeParams: InitializeParams) {
    super.initializeParams(initializeParams)
    val capabilities = initializeParams.capabilities ?: return
    // The user can set other experimental capabilities in the server settings of LSP4IJ. Keep them when they are a map.
    val other = when (val experimental = capabilities.experimental) {
      null -> emptyMap<Any?, Any?>()
      is Map<*, *> -> experimental
      else -> return
    }
    capabilities.experimental = other + (CSHARP to mapOf(METADATA_URIS to true))
  }

  private companion object {
    const val CSHARP = "csharp"
    const val METADATA_URIS = "metadataUris"
  }

  override fun findFileByUri(fileUri: String): VirtualFile? = metadataFiles.findFile(fileUri) ?: super.findFileByUri(fileUri)

  override fun getFileUri(file: VirtualFile): URI? = metadataFiles.uriOf(file) ?: super.getFileUri(file)

  override fun toString(file: VirtualFile): String? = metadataFiles.uriOf(file)?.toString() ?: super.toString(file)
}
