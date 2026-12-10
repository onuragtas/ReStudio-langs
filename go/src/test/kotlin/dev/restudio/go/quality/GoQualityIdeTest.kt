package dev.restudio.go.quality

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiManager
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PsiTestUtil
import com.redhat.devtools.lsp4ij.LSPFileSupport
import com.redhat.devtools.lsp4ij.LSPIJUtils
import com.redhat.devtools.lsp4ij.features.completion.LSPCompletionParams
import com.redhat.devtools.lsp4ij.features.documentation.LSPHoverParams
import com.redhat.devtools.lsp4ij.features.navigation.LSPDefinitionParams
import com.redhat.devtools.lsp4ij.features.references.LSPReferenceParams
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Runs the quality cases of `tools/quality/suites/go.json` through LSP4IJ in a sandbox IDE.
 *
 * The probe level (`tools/quality/run.mjs`) sends the same requests to gopls directly. When the two results are
 * different, the cause is in LSP4IJ or in the plugin code.
 *
 * The test needs the real project (`tools/quality/fetch.sh go-fzf`) and gopls. It runs only with the system property
 * `restudio.quality=true` (`./gradlew :go:test -Prestudio.quality=true --tests '*GoQualityIdeTest*'`).
 * It writes the results to `.quality/go-ide.json`.
 *
 * Status (10 December 2026): blocked. LSP4IJ starts gopls through the plugin (status `started`), but the futures of
 * `LSPFileSupport` (definition, references, hover, completion) do not complete in the platform test, also when the
 * file is open in an editor. The test stops after two timeouts. See docs/quality.md, "IDE level".
 */
class GoQualityIdeTest : HeavyPlatformTestCase() {
  private val repo: Path = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
    .first { Files.exists(it.resolve("tools/quality/suites/go.json")) }
  private val suite: JsonObject = JsonParser.parseString(Files.readString(repo.resolve("tools/quality/suites/go.json"))).asJsonObject
  private val root: Path = repo.resolve("testdata/real").resolve(suite["root"].asString)

  override fun runInDispatchThread(): Boolean = false

  // The project directory is the real project, as in the IDE. LSP4IJ starts gopls there and sends it as the root.
  // The platform writes .idea/ into it. Git ignores testdata/real/.
  override fun isCreateDirectoryBasedProject(): Boolean = true

  override fun getProjectDirOrFile(isDirectoryBasedProject: Boolean): Path = root

  override fun shouldRunTest(): Boolean =
    System.getProperty("restudio.quality") == "true" && Files.isDirectory(root) && super.shouldRunTest()

  override fun setUp() {
    super.setUp()
    val dir = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root)!!
    PsiTestUtil.addContentRoot(module, dir)
  }

  fun `test the go cases give the same results through LSP4IJ`() {
    val results = mutableListOf<Map<String, Any?>>()
    val started = System.currentTimeMillis()
    var timeouts = 0
    for (case in suite.getAsJsonArray("cases").map { it.asJsonObject }) {
      // When LSP4IJ gives no answer two times, stop. Each wait takes 60 seconds.
      if (timeouts >= 2) break
      val kind = case["kind"].asString
      if (kind !in setOf("definition", "references", "hover", "completion")) continue
      val t = System.currentTimeMillis()
      val outcome = runCatching { runCase(case) }.getOrElse { listOf("error: ${it.javaClass.simpleName}: ${it.message}") to null }
      timeouts = if (outcome.first.any { "TimeoutException" in it }) timeouts + 1 else 0
      if (timeouts > 0) {
        // Show the server state for the timeout. It tells if the server did not start or if only the answer is missing.
        val servers = com.redhat.devtools.lsp4ij.LanguageServiceAccessor.getInstance(project).startedServers
        println("SERVERS " + servers.map { "${it.serverDefinition.id} ${it.serverStatus}" })
      }
      results += mapOf("id" to case["id"].asString, "kind" to kind, "pass" to outcome.first.isEmpty(), "fail" to outcome.first,
                       "actual" to outcome.second, "ms" to System.currentTimeMillis() - t)
      println("${if (outcome.first.isEmpty()) "PASS" else "FAIL"} ${case["id"].asString}: ${outcome.first.joinToString("; ")}")
    }
    val out = repo.resolve(".quality")
    Files.createDirectories(out)
    val json = com.google.gson.GsonBuilder().setPrettyPrinting().create()
      .toJson(mapOf("suite" to "go-ide", "totalMs" to System.currentTimeMillis() - started, "cases" to results))
    Files.writeString(out.resolve("go-ide.json"), json)
  }

  /** Returns the failures and the actual value of one case. */
  private fun runCase(case: JsonObject): Pair<List<String>, Any?> {
    val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root.resolve(case["file"].asString))!!
    val at = case.getAsJsonObject("at")
    val expect = case.getAsJsonObject("expect") ?: JsonObject()
    val (psi, offset) = runReadActionBlocking {
      val psi = PsiManager.getInstance(project).findFile(file)!!
      val document = PsiDocumentManager.getInstance(project).getDocument(psi)!!
      var index = -1
      repeat(at["occurrence"]?.asInt ?: 1) { index = document.text.indexOf(at["find"].asString, index + 1) }
      check(index >= 0) { "case error: ${at["find"].asString} not found" }
      psi to index + (at["offset"]?.asInt ?: 0)
    }
    val (identifier, position) = runReadActionBlocking {
      val document = PsiDocumentManager.getInstance(project).getDocument(psi)!!
      org.eclipse.lsp4j.TextDocumentIdentifier(LSPIJUtils.toUriAsString(file)) to LSPIJUtils.toPosition(offset, document)
    }
    // LSP4IJ connects a document to the server when an editor shows it. Open the file as a user does.
    ApplicationManager.getApplication().invokeAndWait { OpenFileDescriptor(project, file).navigate(true) }
    val support = LSPFileSupport.getSupport(psi)
    val fail = mutableListOf<String>()
    when (case["kind"].asString) {
      "definition" -> {
        val locations = await(support.definitionSupport.getDefinitions(LSPDefinitionParams(identifier, position, offset)))
        val targets = locations.map { relative(it.location().uri) to it.location().range.start.line }
        if (targets.isEmpty()) fail += "no target"
        expect["file"]?.asString?.let { want ->
          val lineContains = expect["lineContains"]?.asString
          if (targets.none { (path, line) -> matches(path, want) && (lineContains == null || lineOf(path, line).contains(lineContains)) }) {
            fail += "no target in $want"
          }
        }
        return fail to targets
      }
      "references" -> {
        support.referenceSupport.cancel()
        val locations = await(support.referenceSupport.getReferences(LSPReferenceParams(identifier, position, offset)))
        val files = locations.map { relative(it.location().uri) }.toSet()
        expect["files"]?.asJsonArray?.map { it.asString }?.forEach { want -> if (files.none { matches(it, want) }) fail += "missing $want" }
        expect["minCount"]?.asInt?.let { if (locations.size < it) fail += "count ${locations.size} < $it" }
        return fail to mapOf("count" to locations.size, "files" to files.take(12))
      }
      "hover" -> {
        support.hoverSupport.cancel()
        // HoverData and CompletionData are not public in LSP4IJ 0.21. Call the methods by reflection.
        val hover = await(call(support.hoverSupport, "getHover", LSPHoverParams(identifier, position, offset)))
        val text = hover.map { record<org.eclipse.lsp4j.Hover>(it, "hover") }
          .joinToString("\n") { h -> h.contents.right?.value ?: h.contents.left.joinToString { c -> c.left ?: c.right.value } }
        expect["contains"]?.asJsonArray?.map { it.asString }?.forEach { if (!text.contains(it)) fail += "no \"$it\"" }
        if (text.isBlank()) fail += "empty hover"
        return fail to text.take(200)
      }
      "completion" -> {
        if (case.has("type")) return listOf("skipped: the IDE runner does not edit documents yet") to null
        support.completionSupport.cancel()
        val data = await(call(support.completionSupport, "getCompletions", LSPCompletionParams(identifier, position, offset, null, false)))
        val labels = data.map { record<org.eclipse.lsp4j.jsonrpc.messages.Either<List<org.eclipse.lsp4j.CompletionItem>, org.eclipse.lsp4j.CompletionList>>(it, "completion") }
          .flatMap { it.right?.items ?: it.left.orEmpty() }.map { it.label }
        expect["labels"]?.asJsonArray?.map { it.asString }?.forEach { if (it !in labels) fail += "no \"$it\"" }
        return fail to labels.take(8)
      }
    }
    return listOf("unsupported kind") to null
  }

  private fun <T> await(future: CompletableFuture<T>): T = future.get(60, TimeUnit.SECONDS)

  @Suppress("UNCHECKED_CAST")
  private fun call(target: Any, method: String, params: Any): CompletableFuture<List<Any>> =
    target.javaClass.getMethod(method, params.javaClass).invoke(target, params) as CompletableFuture<List<Any>>

  /** Reads a component of an LSP4IJ record that is not public (HoverData, CompletionData). */
  @Suppress("UNCHECKED_CAST")
  private fun <T> record(value: Any, component: String): T =
    value.javaClass.getDeclaredMethod(component).apply { isAccessible = true }.invoke(value) as T

  private fun relative(uri: String): String {
    val path = LSPIJUtils.findResourceFor(uri)?.path ?: java.net.URI(uri).path
    return if (path.startsWith("$root/")) path.removePrefix("$root/") else path
  }

  private fun lineOf(path: String, line: Int): String {
    val file = if (path.startsWith("/")) Path.of(path) else root.resolve(path)
    return runCatching { Files.readAllLines(file)[line] }.getOrDefault("")
  }

  private fun matches(actual: String, want: String): Boolean =
    if (want.startsWith("re:")) Regex(want.removePrefix("re:")).containsMatchIn(actual) else actual == want || actual.endsWith("/$want")
}
