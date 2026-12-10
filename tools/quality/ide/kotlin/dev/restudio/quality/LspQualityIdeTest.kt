package dev.restudio.quality

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.progress.impl.CoreProgressManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PsiTestUtil
import com.redhat.devtools.lsp4ij.LSPFileSupport
import com.redhat.devtools.lsp4ij.LSPIJUtils
import com.redhat.devtools.lsp4ij.LanguageServiceAccessor
import com.redhat.devtools.lsp4ij.features.completion.LSPCompletionParams
import com.redhat.devtools.lsp4ij.features.documentation.LSPHoverParams
import com.redhat.devtools.lsp4ij.features.navigation.LSPDefinitionParams
import com.redhat.devtools.lsp4ij.features.references.LSPReferenceParams
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionList
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.jsonrpc.messages.Either
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Runs the quality cases of `tools/quality/suites/<suite>.json` through LSP4IJ and the plugin in a sandbox IDE.
 *
 * The probe level (`tools/quality/run.mjs`) sends the same requests to the server directly. When the two results are
 * different, the cause is in LSP4IJ or in the plugin code.
 *
 * The test needs the real project (`tools/quality/fetch.sh`) and the server. It runs only with the system property
 * `restudio.quality=true` (Gradle property `-Prestudio.quality=true`). It writes the results to
 * `.quality/<suite>-ide.json`. It fails when a case fails that is not in [knownFailures] and not in
 * `tools/quality/baseline.json`.
 *
 * The test sets `intellij.progress.task.ignoreHeadless`. Without it, the platform runs each `Task.Backgroundable`
 * synchronously in a test. LSP4IJ 0.21 starts such a task for each `$/progress` "begin" of the server, on the thread
 * that gives the server messages to LSP4IJ. The task waits for the next `$/progress` message, which only that blocked
 * thread can give. Thus no message of the server goes on, and all the futures stay open.
 *
 * This file is in `tools/quality/ide/` because each language module compiles it into its own tests.
 */
abstract class LspQualityIdeTest : HeavyPlatformTestCase() {
  /** The name of the suite file without `.json`. */
  protected abstract val suiteName: String

  /** The ids of the cases that fail at the IDE level for a known reason (see docs/quality.md). */
  protected open val knownFailures: Set<String> = emptySet()

  /** The case kinds that this runner supports. The other kinds are not run. */
  private val kinds = setOf("definition", "references", "hover", "completion")

  private val repo: Path = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
    .first { Files.exists(it.resolve("tools/quality/suites")) }
  private val suite: JsonObject by lazy {
    JsonParser.parseString(Files.readString(repo.resolve("tools/quality/suites/$suiteName.json"))).asJsonObject
  }
  private val root: Path by lazy { repo.resolve("testdata/real").resolve(suite["root"].asString) }
  private var ignoreHeadless: String? = null

  override fun runInDispatchThread(): Boolean = false

  // The project directory is the real project, as in the IDE. LSP4IJ starts the server there and sends it as the root.
  // The platform writes .idea/ into it. Git ignores testdata/real/.
  override fun isCreateDirectoryBasedProject(): Boolean = true

  override fun getProjectDirOrFile(isDirectoryBasedProject: Boolean): Path = root

  override fun shouldRunTest(): Boolean =
    System.getProperty("restudio.quality") == "true" && Files.isDirectory(root) && super.shouldRunTest()

  override fun setUp() {
    ignoreHeadless = System.setProperty(IGNORE_HEADLESS, "true")
    super.setUp()
    // The results go to the standard library and to the module caches outside the project.
    val roots = listOf(System.getProperty("user.home"), "/opt", "/usr", "/Library").filter { Files.isDirectory(Path.of(it)) }
    VfsRootAccess.allowRootAccess(testRootDisposable, *roots.toTypedArray())
    val dir = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root)!!
    PsiTestUtil.addContentRoot(module, dir)
  }

  override fun tearDown() {
    try {
      super.tearDown()
    }
    finally {
      if (ignoreHeadless == null) System.clearProperty(IGNORE_HEADLESS) else System.setProperty(IGNORE_HEADLESS, ignoreHeadless!!)
    }
  }

  /** Runs the cases. A subclass calls it from its test method. */
  protected fun runSuite() {
    val results = mutableListOf<Map<String, Any?>>()
    val started = System.currentTimeMillis()
    awaitReady()
    val readyMs = System.currentTimeMillis() - started
    var timeouts = 0
    for (case in suite.getAsJsonArray("cases").map { it.asJsonObject }) {
      // When LSP4IJ gives no answer two times, stop. Each wait takes 60 seconds.
      if (timeouts >= 2) break
      val kind = case["kind"].asString
      if (kind !in kinds) continue
      val t = System.currentTimeMillis()
      val outcome = runCatching { runCase(case) }.getOrElse { listOf("error: ${it.javaClass.simpleName}: ${it.message}") to null }
      timeouts = if (outcome.first.any { "TimeoutException" in it }) timeouts + 1 else 0
      if (timeouts > 0) {
        // The server state tells if the server did not start or if only the answer is missing.
        val servers = LanguageServiceAccessor.getInstance(project).startedServers
        println("SERVERS " + servers.map { "${it.serverDefinition.id} ${it.serverStatus}" })
      }
      results += mapOf("id" to case["id"].asString, "kind" to kind, "pass" to outcome.first.isEmpty(), "fail" to outcome.first,
                       "actual" to outcome.second, "ms" to System.currentTimeMillis() - t)
      println("${if (outcome.first.isEmpty()) "PASS" else "FAIL"} ${case["id"].asString}: ${outcome.first.joinToString("; ")}")
    }
    val out = repo.resolve(".quality")
    Files.createDirectories(out)
    val json = GsonBuilder().setPrettyPrinting().create()
      .toJson(mapOf("suite" to "$suiteName-ide", "readyMs" to readyMs, "totalMs" to System.currentTimeMillis() - started, "cases" to results))
    Files.writeString(out.resolve("$suiteName-ide.json"), json)

    val baseline = JsonParser.parseString(Files.readString(repo.resolve("tools/quality/baseline.json"))).asJsonObject
      .getAsJsonArray(suiteName)?.map { it.asString }?.toSet().orEmpty()
    val unexpected = results.filter { it["pass"] == false && it["id"] !in baseline && it["id"] !in knownFailures }
    assertTrue("Cases ran: ${results.size}", results.isNotEmpty())
    assertTrue("New failures: " + unexpected.joinToString { "${it["id"]} ${it["fail"]}" }, unexpected.isEmpty())
    val fixed = results.filter { it["pass"] == true && it["id"] in knownFailures }.map { it["id"] }
    if (fixed.isNotEmpty()) println("Known failures that pass now (remove them from knownFailures): $fixed")
  }

  /**
   * Waits for the server as the probe level does: the definition at `suite.ready` gives a location, then the progress
   * of the server stops (LSP4IJ shows each `$/progress` as a background task). Before that, some servers answer from a
   * partial state. For example vtsls answers from its syntax server while it loads the project.
   */
  private fun awaitReady() {
    val ready = suite.getAsJsonObject("ready") ?: return
    val case = JsonObject().apply {
      addProperty("id", "ready")
      addProperty("kind", "definition")
      add("file", ready["file"])
      add("at", ready["at"])
    }
    val until = System.currentTimeMillis() + (suite["readyTimeoutMs"]?.asLong ?: 180_000)
    while (System.currentTimeMillis() < until) {
      val (fail, _) = runCatching { runCase(case) }.getOrElse { listOf("error") to null }
      if (fail.isEmpty()) break
      Thread.sleep(500)
    }
    val settle = System.currentTimeMillis() + (suite["settleMs"]?.asLong ?: 30_000)
    while (System.currentTimeMillis() < settle && CoreProgressManager.getCurrentIndicators().any { it.isRunning }) Thread.sleep(250)
  }

  /** Returns the failures and the actual value of one case. */
  private fun runCase(case: JsonObject): Pair<List<String>, Any?> {
    val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root.resolve(case["file"].asString))!!
    // LSP4IJ connects a document to the server when an editor shows it. Open the file as a user does.
    ApplicationManager.getApplication().invokeAndWait { OpenFileDescriptor(project, file).navigate(true) }
    val (psi, document) = runReadActionBlocking {
      val psi = PsiManager.getInstance(project).findFile(file)!!
      psi to PsiDocumentManager.getInstance(project).getDocument(psi)!!
    }
    val at = case.getAsJsonObject("at")
    var offset = runReadActionBlocking {
      var index = -1
      repeat(at["occurrence"]?.asInt ?: 1) { index = document.text.indexOf(at["find"].asString, index + 1) }
      check(index >= 0) { "case error: ${at["find"].asString} not found" }
      index + (at["offset"]?.asInt ?: 0)
    }
    val typed = case["type"]?.asString
    if (typed == null) return request(case, file, psi, document, offset)
    // Type the text as a user does. LSP4IJ sends the change to the server. Then put the old text back.
    edit(document) { it.insertString(offset, typed) }
    offset += typed.length - (case["cursorBack"]?.asInt ?: 0)
    try {
      return request(case, file, psi, document, offset)
    }
    finally {
      val start = offset - typed.length + (case["cursorBack"]?.asInt ?: 0)
      edit(document) { it.deleteString(start, start + typed.length) }
      ApplicationManager.getApplication().invokeAndWait { FileDocumentManager.getInstance().saveDocument(document) }
    }
  }

  private fun edit(document: Document, change: (Document) -> Unit) {
    ApplicationManager.getApplication().invokeAndWait {
      WriteCommandAction.runWriteCommandAction(project) {
        change(document)
        PsiDocumentManager.getInstance(project).commitDocument(document)
      }
    }
  }

  private fun request(case: JsonObject, file: VirtualFile, psi: PsiFile, document: Document, offset: Int): Pair<List<String>, Any?> {
    val identifier = TextDocumentIdentifier(LSPIJUtils.toUriAsString(file))
    val position = runReadActionBlocking { LSPIJUtils.toPosition(offset, document) }
    val expect = case.getAsJsonObject("expect") ?: JsonObject()
    val support = LSPFileSupport.getSupport(psi)
    val fail = mutableListOf<String>()
    when (case["kind"].asString) {
      "definition" -> {
        support.definitionSupport.cancel()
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
        val text = hover.map { record<Hover>(it, "hover") }
          .joinToString("\n") { h -> h.contents.right?.value ?: h.contents.left.joinToString { c -> c.left ?: c.right.value } }
        expect["contains"]?.asJsonArray?.map { it.asString }?.forEach { if (!text.contains(it)) fail += "no \"$it\"" }
        if (text.isBlank()) fail += "empty hover"
        return fail to text.take(200)
      }
      "completion" -> {
        val want = expect["labels"]?.asJsonArray?.map { it.asString }.orEmpty()
        // The server can need time after a change, as at the probe level: try again up to 3 times.
        var labels = emptyList<String>()
        for (attempt in 0 until (case["retries"]?.asInt ?: 3)) {
          if (attempt > 0) Thread.sleep(1500)
          support.completionSupport.cancel()
          val data = await(call(support.completionSupport, "getCompletions", LSPCompletionParams(identifier, position, offset, null, false)))
          labels = data.map { record<Either<List<CompletionItem>, CompletionList>>(it, "completion") }
            .flatMap { it.right?.items ?: it.left.orEmpty() }.map { it.label }
          if (labels.isNotEmpty() && labels.containsAll(want)) break
        }
        if (labels.isEmpty()) fail += "empty list"
        want.forEach { if (it !in labels) fail += "no \"$it\"" }
        expect["notLabels"]?.asJsonArray?.map { it.asString }?.forEach { if (it in labels) fail += "unexpected \"$it\"" }
        return fail to mapOf("count" to labels.size, "sample" to labels.take(8))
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

  private companion object {
    /** Makes the platform run the background tasks in the background also in a test (`CoreProgressManager`). */
    const val IGNORE_HEADLESS = "intellij.progress.task.ignoreHeadless"
  }
}
