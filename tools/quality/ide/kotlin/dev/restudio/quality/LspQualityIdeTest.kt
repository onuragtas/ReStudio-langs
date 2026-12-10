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
import com.redhat.devtools.lsp4ij.DocumentContentSynchronizer
import com.redhat.devtools.lsp4ij.LSPFileSupport
import dev.restudio.core.lsp.TracingClientFeatures
import com.redhat.devtools.lsp4ij.LSPIJUtils
import com.redhat.devtools.lsp4ij.LanguageServiceAccessor
import com.redhat.devtools.lsp4ij.features.completion.LSPCompletionParams
import com.redhat.devtools.lsp4ij.features.documentation.LSPHoverParams
import com.redhat.devtools.lsp4ij.features.navigation.LSPDefinitionParams
import com.redhat.devtools.lsp4ij.features.references.LSPReferenceParams
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionList
import org.eclipse.lsp4j.Hover
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.registry.Registry
import com.redhat.devtools.lsp4ij.features.diagnostics.LSPDiagnosticsForServer
import com.redhat.devtools.lsp4ij.features.implementation.LSPImplementationParams
import com.redhat.devtools.lsp4ij.features.typeDefinition.LSPTypeDefinitionParams
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.RenameFile
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.SignatureHelpParams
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

  /**
   * The case kinds that this runner supports. Not run: `formatting` (LSP4IJ formats through the platform reformat, which
   * changes the document) and `workspaceSymbol` (LSP4IJ gives the symbols to Go to Symbol only).
   */
  private val kinds = setOf(
    "definition", "typeDefinition", "implementation", "references", "hover", "signatureHelp", "completion", "documentSymbol",
    "rename", "renameRejected", "diagnostics",
  )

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
    // The rename preview waits for the user. The test reads the edit that LSP4IJ would apply instead.
    Registry.get(TracingClientFeatures.RENAME_PREVIEW_KEY).setValue(false, testRootDisposable)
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
    // A server can start a progress just after the ready answer (Phpactor: "Indexing workspace"), and LSP4IJ starts
    // its task a moment later. Thus wait until no task runs for SETTLE_QUIET_MS.
    val settle = System.currentTimeMillis() + (suite["settleMs"]?.asLong ?: 30_000)
    var quietSince = System.currentTimeMillis()
    while (System.currentTimeMillis() < settle && System.currentTimeMillis() - quietSince < SETTLE_QUIET_MS) {
      if (CoreProgressManager.getCurrentIndicators().any { it.isRunning }) quietSince = System.currentTimeMillis()
      Thread.sleep(250)
    }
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
    var offset = case.getAsJsonObject("at")?.let { offsetOf(document, it) } ?: 0
    val typed = case["type"]?.asString
    val change = case.getAsJsonObject("edit")
    // `type` types the text at `at` as a user does (completion, signature help). `edit` changes the text at its own
    // position (diagnostics). LSP4IJ sends the change to the server. After the request the old text comes back.
    val restore: (() -> Unit)? = when {
      typed != null -> {
        val start = offset
        edit(document) { it.insertString(start, typed) }
        offset += typed.length - (case["cursorBack"]?.asInt ?: 0)
        val undo: () -> Unit = { edit(document) { it.deleteString(start, start + typed.length) } }
        undo
      }
      change != null -> {
        val start = offsetOf(document, change.getAsJsonObject("at"))
        val insert = change["insert"].asString
        val removed = runReadActionBlocking { document.getText(TextRange(start, start + (change["replace"]?.asInt ?: 0))) }
        snapshotDiagnostics(file)
        edit(document) { it.replaceString(start, start + removed.length, insert) }
        val undo: () -> Unit = { edit(document) { it.replaceString(start, start + insert.length, removed) } }
        undo
      }
      else -> null
    }
    try {
      return request(case, file, psi, document, offset)
    }
    finally {
      if (restore != null) {
        snapshotDiagnostics(file)
        restore()
        ApplicationManager.getApplication().invokeAndWait { FileDocumentManager.getInstance().saveDocument(document) }
      }
    }
  }

  private fun offsetOf(document: Document, at: JsonObject): Int = runReadActionBlocking {
    var index = -1
    repeat(at["occurrence"]?.asInt ?: 1) { index = document.text.indexOf(at["find"].asString, index + 1) }
    check(index >= 0) { "case error: ${at["find"].asString} not found" }
    index + (at["offset"]?.asInt ?: 0)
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
      "typeDefinition", "implementation" -> {
        val locations = if (case["kind"].asString == "typeDefinition") {
          support.typeDefinitionSupport.cancel()
          await(support.typeDefinitionSupport.getTypeDefinitions(LSPTypeDefinitionParams(identifier, position, offset)))
        }
        else {
          support.implementationSupport.cancel()
          await(support.implementationSupport.getImplementations(LSPImplementationParams(identifier, position, offset)))
        }
        val targets = locations.map { relative(it.location().uri) to it.location().range.start.line }
        if (targets.isEmpty()) fail += "no target"
        expect["count"]?.asInt?.let { if (targets.size != it) fail += "count ${targets.size} != $it" }
        expect["minCount"]?.asInt?.let { if (targets.size < it) fail += "count ${targets.size} < $it" }
        expect["file"]?.asString?.let { want ->
          val lineContains = expect["lineContains"]?.asString
          if (targets.none { (path, line) -> matches(path, want) && (lineContains == null || lineOf(path, line).contains(lineContains)) }) {
            fail += "no target in $want"
          }
        }
        expect["files"]?.asJsonArray?.map { it.asString }?.forEach { want -> if (targets.none { matches(it.first, want) }) fail += "no target in $want" }
        return fail to targets.take(5)
      }
      "signatureHelp" -> {
        support.signatureHelpSupport.cancel()
        val help = await(support.signatureHelpSupport.getSignatureHelp(SignatureHelpParams(identifier, position)))
        val label = help?.signatures?.getOrNull(help.activeSignature ?: 0)?.label
        if (label == null) fail += "no signature"
        expect["contains"]?.asJsonArray?.map { it.asString }?.forEach { if (label?.contains(it) != true) fail += "no \"$it\"" }
        return fail to label?.take(160)
      }
      "documentSymbol" -> {
        support.documentSymbolSupport.cancel()
        val names = mutableListOf<String>()
        fun walk(symbols: List<DocumentSymbol>) = symbols.forEach { names += it.name; walkChildren(it, names) }
        walk(await(support.documentSymbolSupport.getDocumentSymbols(DocumentSymbolParams(identifier))).map { it.documentSymbol })
        expect["names"]?.asJsonArray?.map { it.asString }?.forEach { want ->
          if (names.none { it == want || it.startsWith("$want(") || it.startsWith("$want :") }) fail += "no \"$want\""
        }
        expect["minCount"]?.asInt?.let { if (names.size < it) fail += "count ${names.size} < $it" }
        return fail to mapOf("count" to names.size, "sample" to names.take(10))
      }
      "rename" -> {
        val result = rename(psi, identifier, position, case["newName"].asString)
        val edits = result.getOrElse { return listOf("no edit: ${it.cause?.message ?: it.message}") to null }
        val files = edits.keys.toList()
        val total = edits.values.sum()
        if (edits.isEmpty()) fail += "no edit"
        val want = expect["files"]?.asJsonArray?.map { it.asString }.orEmpty()
        want.forEach { f -> if (files.none { matches(it, f) }) fail += "missing $f" }
        if (expect["exactFiles"]?.asBoolean == true && files.size != want.size) fail += "${files.size} files, want ${want.size}"
        expect["minEdits"]?.asInt?.let { if (total < it) fail += "edits $total < $it" }
        expect["edits"]?.asInt?.let { if (total != it) fail += "edits $total != $it" }
        val outside = files.filter { it.startsWith("/") || Regex("(^|/)(vendor|node_modules)/").containsMatchIn(it) }
        if (outside.isNotEmpty()) fail += "edits outside the project sources: ${outside.take(3).joinToString()}"
        return fail to mapOf("edits" to total, "files" to files)
      }
      "renameRejected" -> {
        // The client must refuse: prepareRename gives nothing or an error, or rename gives no edit.
        support.prepareRenameSupport.cancel()
        val prepare = runCatching {
          val params = create("rename.LSPPrepareRenameParams", identifier, position, offset, document, psi)
          await(call(support.prepareRenameSupport, "getPrepareRenameResult", params))
        }
        val renamed = rename(psi, identifier, position, case["newName"]?.asString ?: "Renamed")
        val prepareRejects = prepare.isFailure || prepare.getOrNull().isNullOrEmpty()
        val renameRejects = renamed.isFailure || renamed.getOrNull().isNullOrEmpty()
        if (!prepareRejects && !renameRejects) fail += "the rename is accepted"
        else if (!renameRejects) fail += "prepareRename rejects, but rename edits ${renamed.getOrNull()!!.size} files"
        fun reason(r: Result<*>) = r.exceptionOrNull()?.let { "error: " + (it.cause?.message ?: it.message)?.take(120) }
        return fail to mapOf(
          "prepareRename" to (reason(prepare) ?: prepare.getOrNull()?.size?.let { "$it results" }),
          "rename" to (reason(renamed) ?: renamed.getOrNull()?.keys),
        )
      }
      "diagnostics" -> return diagnostics(case, file, expect)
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

  /**
   * Sends `textDocument/rename` through LSP4IJ (`LSPRenameSupport`) and the plugin wrappers, and returns the number of
   * edits by file. The test does not apply the edit. The rename preview of the plugin is off in this test, thus the
   * result is the edit that LSP4IJ would apply (after the plugin removed the library edits). A rejected rename fails.
   */
  private fun rename(psi: PsiFile, identifier: TextDocumentIdentifier, position: Position, newName: String): Result<Map<String, Int>> = runCatching {
    // As LSPRenameHandler: only the servers that can rename this file (for example not Tailwind for a .tsx file).
    val servers = await(LanguageServiceAccessor.getInstance(project).getLanguageServers(
      psi, { it.renameFeature.isEnabled(psi) }, { it.renameFeature.isRenameSupported(psi) }))
    val params = create("rename.LSPRenameParams", identifier, position, servers) as RenameParams
    params.newName = newName
    val support = LSPFileSupport.getSupport(psi).renameSupport
    support.cancel()
    val out = linkedMapOf<String, Int>()
    for (data in await(call(support, "getRename", params))) {
      val edit = record<WorkspaceEdit>(data, "edit")
      edit.changes?.forEach { (uri, edits) -> out.merge(relative(uri), edits.size, Int::plus) }
      edit.documentChanges?.forEach { change ->
        if (change.isLeft) out.merge(relative(change.left.textDocument.uri), change.left.edits.size, Int::plus)
        else (change.right as? RenameFile)?.let { out["${relative(it.oldUri)} -> ${relative(it.newUri)}"] = 1 }
      }
    }
    out
  }

  /** The diagnostics maps of LSP4IJ (by server) for each file before the last change of the test. */
  private val staleDiagnostics = mutableMapOf<VirtualFile, Map<String, Any?>>()

  /**
   * Returns the current diagnostics of [file] in LSP4IJ, and for each server the object that holds them. LSP4IJ 0.21
   * replaces the private map `LSPDiagnosticsForServer.diagnostics` for each update (push or pull), so a new object tells
   * that the server published again. The map is `null` before the first update.
   */
  private fun currentDiagnostics(file: VirtualFile): Pair<Map<String, Any?>, List<Diagnostic>> = runReadActionBlocking {
    val psi = PsiManager.getInstance(project).findFile(file) ?: return@runReadActionBlocking emptyMap<String, Any?>() to emptyList()
    val uri = LSPIJUtils.toUri(file)
    val holders = mutableMapOf<String, Any?>()
    val items = mutableListOf<Diagnostic>()
    LanguageServiceAccessor.getInstance(project).processLanguageServers(psi) { wrapper ->
      val document = wrapper.getOpenedDocument(uri) ?: return@processLanguageServers
      holders[wrapper.serverDefinition.id] = LSPDiagnosticsForServer::class.java.getDeclaredField("diagnostics")
        .apply { isAccessible = true }.get(document.diagnosticsForServer)
      items += document.diagnostics
    }
    holders to items
  }

  private fun snapshotDiagnostics(file: VirtualFile) {
    staleDiagnostics[file] = currentDiagnostics(file).first
  }

  /**
   * Asks the pull servers (Roslyn LS) for the diagnostics of the current text.
   *
   * In unit test mode LSP4IJ 0.21 sends `textDocument/diagnostic` at once on the current thread, but `didChange` on
   * another thread (`DocumentContentSynchronizer.processPullDiagnosticIfNeeded`). The trace shows the pull before the
   * change, and no pull after it. Thus the diagnostics of the previous text stay. The IDE (not unit test mode) sends
   * the pull after the change with a delay of 500 ms. This method sends the pending change and then one more pull.
   */
  private fun pullAgain(file: VirtualFile) {
    val synchronizers = runReadActionBlocking {
      val psi = PsiManager.getInstance(project).findFile(file) ?: return@runReadActionBlocking emptyList()
      val uri = LSPIJUtils.toUri(file)
      val found = mutableListOf<DocumentContentSynchronizer>()
      LanguageServiceAccessor.getInstance(project).processLanguageServers(psi) { wrapper ->
        wrapper.getOpenedDocument(uri)?.synchronizer?.let { found += it }
      }
      found
    }
    for (synchronizer in synchronizers.filter { it.isPullDiagnosticsSupported }) {
      synchronizer.flushPendingChanges().get(10, TimeUnit.SECONDS)
      // The change goes to the writer thread of the connection. Give it time to go out before the pull.
      Thread.sleep(300)
      synchronizer.refreshPullDiagnostic(DocumentContentSynchronizer.RefreshPullDiagnosticOrigin.ON_WORKSPACE_REFRESH)
    }
  }

  /** `true` when a server updated the diagnostics of the file after [stale]. */
  private fun published(holders: Map<String, Any?>, stale: Map<String, Any?>?): Boolean =
    holders.any { (id, holder) -> holder != null && holder !== stale?.get(id) }

  /** Waits as the probe level does: a publish after the last change, then a quiet time (`diagnosticsQuietMs`). */
  private fun diagnostics(case: JsonObject, file: VirtualFile, expect: JsonObject): Pair<List<String>, Any?> {
    val started = System.currentTimeMillis()
    val until = started + (case["timeoutMs"]?.asLong ?: 60_000)
    val stale = staleDiagnostics[file]
    pullAgain(file)
    var state = currentDiagnostics(file)
    while (!published(state.first, stale) && System.currentTimeMillis() < until) {
      Thread.sleep(50)
      state = currentDiagnostics(file)
    }
    val timeout = !published(state.first, stale)
    val firstMs = System.currentTimeMillis() - started
    if (!timeout) {
      var last = state.first
      var quietSince = System.currentTimeMillis()
      while (System.currentTimeMillis() - quietSince < (suite["diagnosticsQuietMs"]?.asLong ?: 1500) && System.currentTimeMillis() < until) {
        Thread.sleep(100)
        state = currentDiagnostics(file)
        if (published(state.first, last)) { last = state.first; quietSince = System.currentTimeMillis() }
      }
    }
    val level = mapOf("error" to 1, "warning" to 2, "information" to 3, "hint" to 4)[expect["severity"]?.asString] ?: 1
    val items = if (timeout) emptyList() else state.second.filter { (it.severity?.value ?: 1) <= level }
    val fail = mutableListOf<String>()
    fun text(d: Diagnostic): String = d.message.left ?: d.message.right.value
    val expectsProblems = expect.has("minCount") || expect.has("messages") || expect.has("codes") || expect.has("line")
    if (timeout && ((suite["publishesEmpty"]?.asBoolean ?: true) || expectsProblems)) fail += "no diagnostics published"
    expect["count"]?.asInt?.let { if (items.size != it) fail += "count ${items.size} != $it" }
    expect["minCount"]?.asInt?.let { if (items.size < it) fail += "count ${items.size} < $it" }
    expect["messages"]?.asJsonArray?.map { it.asString }?.forEach { w -> if (items.none { text(it).contains(w) }) fail += "no message with \"$w\"" }
    fun code(d: Diagnostic) = d.code?.let { it.left ?: it.right?.toString() }
    expect["codes"]?.asJsonArray?.map { it.asString }?.forEach { w -> if (items.none { code(it) == w }) fail += "no code $w" }
    expect["line"]?.asInt?.let { line -> if (items.none { it.range.start.line + 1 == line }) fail += "nothing on line $line" }
    return fail to mapOf(
      "ms" to if (timeout) null else firstMs, "count" to items.size,
      "messages" to items.take(4).map { "${it.range.start.line + 1}: ${code(it)?.let { c -> "[$c] " } ?: ""}${text(it).replace(Regex("\\s+"), " ").take(110)}" },
    )
  }

  private fun walkChildren(symbol: DocumentSymbol, names: MutableList<String>) {
    symbol.children?.forEach { names += it.name; walkChildren(it, names) }
  }

  private fun <T> await(future: CompletableFuture<T>): T = future.get(60, TimeUnit.SECONDS)

  @Suppress("UNCHECKED_CAST")
  private fun call(target: Any, method: String, params: Any): CompletableFuture<List<Any>> =
    target.javaClass.getMethod(method, params.javaClass).invoke(target, params) as CompletableFuture<List<Any>>

  /** Creates an LSP4IJ parameter object that is not public (`com.redhat.devtools.lsp4ij.features.<name>`). */
  private fun create(name: String, vararg args: Any): Any {
    val type = Class.forName("com.redhat.devtools.lsp4ij.features.$name", true, LSPFileSupport::class.java.classLoader)
    val constructor = type.declaredConstructors.single { it.parameterCount == args.size }.apply { isAccessible = true }
    return constructor.newInstance(*args)
  }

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

    /** The time without a running progress task after which the server is ready for the cases. */
    const val SETTLE_QUIET_MS = 3000L
  }
}
