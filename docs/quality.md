# Language feature quality (Faz 8, "Ölçüm")

This file records the quality cases of the language plugins and the results of the last full run.
The cases run against real open-source projects, not against the small samples in `testdata/`.

## Projects

`tools/quality/fetch.sh` gets each project at a pinned commit into `testdata/real/` and installs its dependencies.
Git ignores `testdata/real/` and `.quality/`.

| Suite | Project | Commit | Size | Server (pinned in the plugin) |
| --- | --- | --- | --- | --- |
| go | [junegunn/fzf](https://github.com/junegunn/fzf), a Go CLI | `75bf7e10a3` | 22k lines in `src/`, one 9k-line file | gopls v0.24.0 |
| dotnet | [jasontaylordev/CleanArchitecture](https://github.com/jasontaylordev/CleanArchitecture), `.slnx` with 13 projects | `daf46a6d25` | 3.6k lines | Roslyn LS 5.13.0-1.26514.10 (`solution/open`) |
| php | [laravelio/laravel.io](https://github.com/laravelio/laravel.io), a Laravel 13 app | `bc2bc721ae` | 205 files in `app/`, 9.2k lines | Phpactor 2026.10.07.0 |
| web | [alan2207/bulletproof-react](https://github.com/alan2207/bulletproof-react), `apps/react-vite` | `9506629ed0` | 128 files, 6.8k lines, TS 5.4 | vtsls 0.3.0 (TypeScript 5.9.3 inside) |

The .NET project treats NuGet audit warnings as errors, and its pinned packages have advisories. The restore and the
suite set `NuGetAudit=false`. Without it, the restore of 8 of the 13 projects fails.

## How to run

```bash
tools/quality/fetch.sh                 # once, about 3 minutes
tools/quality/run-all.sh               # all suites, about 3 minutes; prints the Markdown report
tools/quality/run-all.sh go            # one suite
node tools/quality/run.mjs tools/quality/suites/php.json .quality --only def-vendor,diag-clean-model
node tools/quality/report.mjs --baseline tools/quality/baseline.json   # exit 1 for a new failure
```

- `tools/quality/suites/<lang>.json`: the server command and settings (the same as the plugin sends), and the cases.
- `tools/quality/run.mjs`: a headless LSP client. It starts one server, opens files, runs each case and compares the
  answer with the expected result. It measures the timings. It does not change files on the disk: an edit is a
  `didChange` that it reverts. It sends incremental changes when the server accepts them, as LSP4IJ does.
- Output: `.quality/<suite>.json` (results), `.quality/<suite>.trace.jsonl` (all LSP traffic), `.quality/<suite>.stderr.log`.
- `tools/quality/baseline.json`: the known failures. CI fails only for a failure that is not in this list.

Case kinds: `definition`, `typeDefinition`, `implementation`, `references`, `rename`, `renameRejected`, `hover`,
`signatureHelp`, `completion` (optionally after typing text), `documentSymbol`, `workspaceSymbol`, `diagnostics`
(optionally after an edit) and `formatting`. The expected results come from the project sources (grep and reading),
not from the server answers.

## Results (10 December 2026)

128 cases. Machine: Apple Silicon, macOS, load average 4-5 (other sessions ran). The run took 2 min 41 s.

| Feature | go | dotnet | php | web |
| --- | --- | --- | --- | --- |
| definition | ✅ 8/8 | ✅ 5/5 | ⚠️ 8/9 | ✅ 6/6 |
| definition (library) | ✅ 2/2 | ✅ 2/2 | ✅ 1/1 | ✅ 2/2 |
| references | ✅ 4/4 | ✅ 3/3 | ⚠️ 2/3 | ✅ 3/3 |
| rename | ✅ 3/3 | ✅ 3/3 | ⚠️ 3/4 | ✅ 5/5 |
| rename (rejected) | ⚠️ 1/2 | ✅ 2/2 | ⚠️ 1/2 | ✅ 1/1 |
| hover | ✅ 2/2 | ✅ 2/2 | ✅ 2/2 | ✅ 2/2 |
| signatureHelp | ✅ 1/1 | ✅ 1/1 | ✅ 1/1 | ✅ 1/1 |
| completion | ✅ 4/4 | ✅ 3/3 | ✅ 4/4 | ✅ 4/4 |
| documentSymbol | ✅ 1/1 | ✅ 1/1 | ✅ 1/1 | ✅ 1/1 |
| workspaceSymbol | ✅ 1/1 | ✅ 1/1 | ✅ 1/1 | ✅ 1/1 |
| diagnostics | ✅ 4/4 | ✅ 5/5 | ✅ 4/4 | ✅ 4/4 |
| formatting | ✅ 2/2 | ✅ 2/2 | — (1) | ✅ 2/2 |
| **All** | **33/34** | **30/30** | **28/32** (4) | **32/32** |

(4) The php column is from a second run on the same day, after the PHP fixes of the `php-quality` branch: 25/32 before,
28/32 after (2 of 2 runs). The suite now copies two client behaviors of the PHP plugin: it ignores
`worse.missing_member` (Laravel project) and it sends `didSave` again for the files whose lint Phpactor discarded
(`clientRelint`, see the failures below). The php timings did not change (completion p50 120-135 ms).

(1) Phpactor has no `textDocument/formatting` (`HandlerNotFound`). The IDE formats PHP with php-cs-fixer or Pint
(`PhpFormattingService`), not with the server.

### Timings

| Suite | initialize | First open: warm (cold) | Completion p50 / p95 (n=30) | Large file: lines, first diagnostics, error after edit |
| --- | --- | --- | --- | --- |
| go | 20 ms | 0.5 s (3.6 s) | 39 / 51 ms | `src/terminal.go` 9014, 6 ms, 8 ms |
| dotnet | 0.9 s | 8.5 s (19.1 s) | 10 / 77 ms | `ApplicationDbContextInitialiser.cs` 111, 133 ms, 115 ms (2) |
| php | 0.3 s | 3.5 s (7.3 s, index 101 s) | 135 / 198 ms | `vendor/.../Eloquent/Builder.php` 2467, 1.0 s, 1.1 s |
| web | 0.1 s | 0.5 s (0.4 s) | 33 / 104 ms | `src/testing/mocks/handlers/discussions.ts` 223, — (3), 566 ms |

- First open: from `initialize` until the first definition request gives a target. "Cold" is the first run after
  the fetch (empty server caches and Phpactor index), at load average 12-44. "Warm" is the run of the table above.
- Completion: 3 positions per suite (member access, identifier prefix, package or static member), 10 times each.
- Large file: open, then the first diagnostics; then insert an error and measure until the error shows.
- (2) The .NET project has no large file (the largest has 123 lines). (3) vtsls publishes nothing for a file without
  problems, so the first-diagnostics time cannot be measured for a clean file.
- The timings are from one machine with other load. Use them as a size, not as a limit. CI does not compare timings.

## Failures (candidate bugs)

| Suite / case | What happens | Where to fix |
| --- | --- | --- |
| go / rename-reject-stdlib | Rename on `fmt.Println`: gopls accepts `prepareRename` and edits 4 GOROOT files (`fmt/print.go`, `testing/testing.go` ...) and 4 project files. | Server behavior. Fixed in the client: `core` (`ServerEdits`) blocks a rename that changes a library file (GOROOT = file outside the project content) and applies no part of it. Test: `ServerEditsTest` with the recorded edit (`gopls-fmt-println.json`). The probe case stays a failure, because it checks the server. |
| php / rename-reject-vendor-method | Rename on `Str::uuid`: Phpactor edits 18 vendor files and 10 project files. The PHP plugin removes the vendor edits, so the project calls change and the vendor declaration does not: the code breaks. | Server behavior. Fixed in the client: `core` blocks the full rename when it changes a file in `vendor/`. No project file changes. Test: `ServerEditsTest` with the recorded edit (`phpactor-str-uuid.json`). The probe case stays a failure. |
| php / rename-method-used-in-blade | Rename of `Thread::isSolved()` changes only `Thread.php`. Two Blade templates call `isSolved()` and break. | Server limit (Phpactor does not index Blade). The client warns: before a PHP rename applies, `BladeUsages` searches the `*.blade.php` files of the project for `->name`, `::name(` and `::$name`. The rename preview shows the hits as "not changed" places, also for a one-file rename. The IDE does not change the templates. Test: `BladeUsagesTest` with the recorded edit. The probe case stays a failure. |
| php / def-facade-user, refs-method-via-facade | `Auth::user()->hasTooManyThreadsToday()`: no definition, and Find Usages misses this call. `Auth::user()` returns `Authenticatable`. | Server limit. The ide-helper files (`ide-helper:generate`, `ide-helper:meta`) do not change it (measured, see below). |

### Fixed on the php-quality branch

| Case | Cause | Fix |
| --- | --- | --- |
| php / diag-clean-controller | 8 false errors on a clean controller, all `worse.missing_member`: Eloquent scopes (`resolved()`, `mostSolutionsInLastDays()`) and static builder calls (`Tag::orderBy`). Phpactor does not know the Laravel magic. With `_ide_helper.php` and `.phpstorm.meta.php` (made with the managed PHP and Composer, ide-helper 3.8): still the same 8 errors. | The PHP plugin ignores `worse.missing_member` in a project with a Laravel content root (`PhpSettings.laravelIgnoreMissingMember`, default on; Settings > PHP > Diagnostics). Other projects keep the diagnostic. Cost: Phpactor also does not show a real missing member (a typing error in a method name) in a Laravel project. |
| php / compl-class-unimported | Not a server limit: Phpactor gives `ArticleRequest (App)` with an `additionalTextEdits` that adds `use App\Http\Requests\ArticleRequest;` (all completors are on by default). The case looked for the label `ArticleRequest`. | The case now expects the Phpactor label and checks the import edit. |
| php / diag-clean-model | Phpactor `DiagnosticsEngine` keeps only one waiting document. Each `didOpen`/`didChange`/`didSave` replaces it, and a lint that ends after a new document comes is discarded. LSP probe, 5 files opened in 0.4 s after `initialized`: 1 of 5 files got diagnostics. Not related to the index. | `PhpactorRelint` (php plugin) finds the open files without a complete lint and sends `didSave` for them one at a time, when the IDE is quiet for 1.5 s (Phpactor lints on save). Same probe: 5 of 5 files got diagnostics, the last one 17 s after the start. The runner copies the class (`tools/quality/phpactor-relint.mjs`). |

The ide-helper measurement also found a bug in the Generate action: `ide-helper:meta` stops with "Allowed memory size
of 134217728 bytes exhausted" with the default `memory_limit` of PHP 8.5 (it writes an 11 MB file). The plugin now runs
the artisan commands with `-d memory_limit=-1`. `ide-helper:models` (not run by the plugin, it needs a database) writes
`@method` tags for the scopes; its effect was not measured.

Two more problems showed only in the runner, not in the IDE path, and the runner now avoids them:

- vtsls 0.3.0 crashes (exit 1, `Debug Failure. Bad line number` in tsserver 5.9.3) when a client sends a full-text
  `didChange` for some files. LSP4IJ sends incremental changes, so the IDE is probably not affected.
- Roslyn LS formatting removes a UTF-8 byte order mark when the client puts it in the document text. An editor does not
  put it in the text, so the IDE is not affected.

The earlier small-sample results stay true: the definitions into libraries work for all four servers (GOROOT, Go
module cache, NuGet metadata as source, `vendor/`, `node_modules`).

## IDE level (LSP4IJ)

`tools/quality/ide/kotlin/dev/restudio/quality/LspQualityIdeTest.kt` runs the cases of a suite through LSP4IJ and the
plugin in a heavy platform test. The project directory is the real project. Each file opens in an editor. The four
language modules compile the runner into their tests (`sourceSets.test`). The test fails for a failed case that is not
in `baseline.json`.

```
./gradlew :go:test -Prestudio.quality=true --tests '*GoQualityIdeTest*'
./gradlew :dotnet:test -Prestudio.quality=true --tests '*DotnetQualityIdeTest*'
./gradlew :php:test -Prestudio.quality=true --tests '*PhpQualityIdeTest*'
./gradlew :web:test -Prestudio.quality=true --tests '*WebQualityIdeTest*'
```

The results go to `.quality/<suite>-ide.json`.

How the runner sends each case kind:

| Kind | Through |
|---|---|
| definition, typeDefinition, implementation, references, hover, signatureHelp, completion, documentSymbol | the `LSPFileSupport` feature of LSP4IJ, as an editor action does |
| rename | `LSPRenameSupport` with the servers that can rename the file (as `LSPRenameHandler`). The plugin wrappers (library edit filter, rename reasons) see the response. The rename preview is off (registry `restudio.lsp.rename.preview`), so the result is the edit that LSP4IJ would apply. The test does not apply it. |
| renameRejected | `LSPPrepareRenameSupport`, then the rename as above |
| diagnostics | the diagnostics that LSP4IJ stores for the open document (push and pull), after a new update and a quiet time of `diagnosticsQuietMs` |

A case with `type` types the text into the document, a case with `edit` changes the text. LSP4IJ sends `didChange`; the
old text comes back after the case. Before the cases, the runner waits as the probe does: the `ready` definition gives a
location, then no progress task runs for 3 s (up to `settleMs`).

Not run at the IDE level: `formatting` (LSP4IJ formats through the platform reformat action, which changes the file;
the platform tests of core cover the formatting options) and `workspaceSymbol` (LSP4IJ gives the symbols only to Go to
Symbol). That is 3 cases for go, dotnet and web and 1 for php.

### Results (10 December 2026)

| Suite | Cases at the IDE level | IDE pass | Probe pass (same cases) | Ready + settle | All cases |
|---|---|---|---|---|---|
| go (gopls) | 31 | 30 | 30 | 4.6 s | 8.8 s |
| dotnet (Roslyn LS) | 27 | 27 | 27 | 7.5 s | 14 s |
| php (Phpactor) | 31 | 25 | 24 | 71 s (index of 24,780 files) | 30 s |
| web (vtsls) | 29 | 29 | 29 | 7.2 s | 9.7 s |

The failures are the ones in `baseline.json` (go 1, php 6). Differences between the IDE and the probe:

- `php/diag-clean-model` passes at the IDE level and fails at the probe level. The probe opens 5 files in 0.4 s, and
  Phpactor publishes nothing for them until they change. The IDE runner opens one file for each case.
- `go/rename-reject-stdlib` (`fmt.Println`) fails at both levels, but the result is different. The probe gets edits in
  GOROOT (`testing.go`) and in 4 project files. In the IDE the library filter removes the GOROOT edits, and the edits
  in the 4 project files stay: with the preview off, LSP4IJ would apply a rename that breaks the code. With the preview
  on, the user sees the edits and the skipped GOROOT files.
- `php/rename-reject-vendor-method` (`Str::uuid`): the same. The filter removes the 18 `vendor/` edits, and 10 project
  files stay. Both results are the reason for the decision "block the whole rename when it edits a library file" (on
  the rename-safety branch, not on this branch).
- The rejected renames give a reason in the IDE. The probe gets `null` from `prepareRename` (Phpactor, Roslyn LS) or an
  error without details (vtsls). In the IDE `PrepareRenameReasons` gives "… cannot rename this element. The server
  found no symbol that it can rename at this position."
- The IDE results give 0-based lines (LSP4IJ `Location`), the probe gives 1-based lines.
- Time per request: the IDE level is slower, usually 2 to 10 times (for example `refs-parseoptions` 415 ms against
  43 ms, `def-module-cache` 1277 ms against 45 ms: the first open of a module cache file in the VFS). One run each, not
  a benchmark.

### Bugs and traps that the IDE level found

- **Roslyn LS diagnostics in the editor (fixed in the dotnet plugin).** Roslyn LS registers about ten
  `textDocument/diagnostic` providers (`DocumentCompilerSemantic`, `DocumentAnalyzerSyntax`, `XamlDiagnostics`, ...).
  The order is not the same in each start (two recorded orders in the diagnostics recordings, a third in this test).
  LSP4IJ 0.21 keeps one identifier only, from the first registration (`LSPDiagnosticFeature.getDiagnosticIdentifier`),
  and pulls only that provider. In one run the first one was `XamlDiagnostics`: all 31 pulls had that identifier, and
  the edits with CS0029, CS0103 and CS1061 showed no error. In another run the first one was
  `DocumentCompilerSemantic` and the compiler errors came. Thus the problems that a C# editor shows depended on the
  start. Fix:
  `RoslynDiagnosticFeature` pulls without an identifier. Then Roslyn LS gives the compiler and the analyzer diagnostics
  together (recorded with the LSP probe, and in this test: CS0029, CS0103, CS1061). Not checked in the fork IDE by hand.
- **Pull before change (test only).** In unit test mode LSP4IJ sends `textDocument/diagnostic` at once on the calling
  thread and `didChange` on another thread. The trace shows the pull before the change and no pull after it, so the
  stored diagnostics are those of the previous text. The IDE (not unit test mode) pulls after the change future with a
  delay of 500 ms. The runner sends the change and pulls again (`DocumentContentSynchronizer.refreshPullDiagnostic`).
- **More servers for one file.** A `.tsx` file has vtsls and the Tailwind server. A rename request to all the servers
  fails with "Unhandled method textDocument/rename" from Tailwind. LSP4IJ itself asks only the servers that can rename;
  the runner does the same. The diagnostics are read for each server.
- **Phpactor index.** Phpactor starts "Indexing workspace" (24,780 files, about 60 s) just after the first answer.
  Before the index is complete, renames fail with "Dirty index file path … cannot be created" and references find
  nothing. A user sees the same in the first minute of a new Laravel project.
- Without the ready wait, vtsls answers from its syntax server while it loads the project (definitions go to the
  import line, hover shows `(loading...)`). A user can see this in the first seconds after the project opens.

### Cause of the old block (futures did not complete)

The block was a deadlock in the test environment, not a bug of the plugins:

1. gopls sends `$/progress` "begin" ("Setting up workspace") after `initialized`.
2. LSP4IJ 0.21 (`LSPProgressManager.createTask`) starts a `Task.Backgroundable` on the thread that gives the server
   messages to LSP4IJ. The task waits in `LSPProgressInfo.getNextProgressNotification` for the next `$/progress`.
3. In a headless or unit test application, `CoreProgressManager.run` runs a backgroundable task synchronously in the
   current thread, unless the system property `intellij.progress.task.ignoreHeadless` is `true`.
4. Thus the message thread waits for a message that only it can give. No server message goes on: no `$/progress`
   "end", no responses. All the futures stay open. The thread dump shows this stack.

`LspQualityIdeTest` sets `intellij.progress.task.ignoreHeadless=true`. The normal IDE is not headless, so the users do
not see this. A headless run of the IDE (for example an inspection run from the command line) can see it.
Possible upstream issue for LSP4IJ: "LSPProgressManager blocks the message thread in a headless application:
`ProgressManager.run(Task.Backgroundable)` runs synchronously there, and the task waits for the next `$/progress` of
the same thread".

The `Unmatched response message` warning in the old note was a second, separate bug in core: see
`FilteringLauncherBuilder`. The lsp4j tracer found the direction of a message from the type of the consumer that it
wraps (`RemoteEndpoint` means "received"). The ReStudio consumers were between the tracer and the `RemoteEndpoint`, so
the trace (`<log>/restudio-lsp/<server>.log`, debug level) wrote all the messages as "Sending" and wrote a warning
for each response. Also the trace did not get the JSON handler of the connection. The builder now puts the tracer
directly around the two consumers of the connection. `FilteringLauncherTraceTest` checks it.

## CI

`.github/workflows/quality.yml` runs on each `v*` tag and by hand. It installs the pinned servers, fetches the projects,
runs the four suites and fails only for a failure that `tools/quality/baseline.json` does not list. It uploads
`.quality/` as an artifact. Expected time: about 10 minutes (setup and restore included).
Not verified: the workflow did not run on GitHub yet (no push). The Linux paths of GOROOT and the NuGet metadata files
can differ from macOS.

A new runner has no Phpactor index. Then references, rename, workspace symbols and class completion fail with
"Dirty index file path ... cannot be created" or give no target, and a rejected rename looks like a pass. The workflow
builds the index first (`phpactor index:build`). The IDE has the same state on a new computer until Phpactor ends its
first index of the project (101 s for laravel.io on a Mac). Not handled in the plugin yet.

## Not checked

- The IDE level for `formatting` and `workspaceSymbol` (see "IDE level"), and the rename preview dialog (the IDE runner
  turns it off).
- Other servers of the same plugins: csharp-ls, Intelephense, `tsc --lsp`, Vue, Angular, Tailwind, ESLint.
- A second run of each case for flakiness, except the php suite (2 of 2 runs with 28/32 after the php-quality fixes).
  Before the fix, `diag-clean-model` failed or passed by timing.
- The relint in the IDE: `PhpactorRelint` has unit tests and the runner copy is measured, but the plugin path
  (LSP4IJ `didSave` from `PhpClientFeatures`) was not run in the fork IDE.
- Phpactor cold start: on the first run for a new project path, references and rename fail with
  `Dirty index file path ... cannot be created` until the index directory exists. Not examined.
- Large files for .NET and web: the projects have none.
