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
| completion | ✅ 4/4 | ✅ 3/3 | ⚠️ 3/4 | ✅ 4/4 |
| documentSymbol | ✅ 1/1 | ✅ 1/1 | ✅ 1/1 | ✅ 1/1 |
| workspaceSymbol | ✅ 1/1 | ✅ 1/1 | ✅ 1/1 | ✅ 1/1 |
| diagnostics | ✅ 4/4 | ✅ 5/5 | ⚠️ 2/4 | ✅ 4/4 |
| formatting | ✅ 2/2 | ✅ 2/2 | — (1) | ✅ 2/2 |
| **All** | **33/34** | **30/30** | **25/32** | **32/32** |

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
| go / rename-reject-stdlib | Rename on `fmt.Println`: gopls accepts `prepareRename` and edits 4 GOROOT files (`fmt/print.go`, `testing/testing.go` ...) and 4 project files. | Client: block library edits. The branch `claude/rename-preview-d22b82` does this in `core` (GOROOT = file outside the project content). Check this case again after the merge. |
| php / rename-reject-vendor-method | Rename on `Str::uuid`: Phpactor edits 18 vendor files and 10 project files. The PHP plugin removes the vendor edits, so the project calls change and the vendor declaration does not: the code breaks. | Client: when a rename edits a library declaration, reject the whole rename, not only the library edits. Check the rename-preview branch for this. |
| php / rename-method-used-in-blade | Rename of `Thread::isSolved()` changes only `Thread.php`. Two Blade templates call `isSolved()` and break. | Server limit (Phpactor does not index Blade). The client can warn: search `*.blade.php` for the old name before it applies the rename. |
| php / diag-clean-controller | 8 false errors on a clean controller: `worse.missing_member` for Eloquent scopes (`resolved()`, `mostSolutionsInLastDays()`) and for static builder calls (`Tag::orderBy`). `Thread.php` alone gives 1 more (`join`). | Server limit (no Laravel magic). Options: Laravel IDE helper stubs, or ignore `worse.missing_member` by default for Laravel projects (`language_server.diagnostic_ignore_codes`, see the diagnostics branch). |
| php / def-facade-user, refs-method-via-facade | `Auth::user()->hasTooManyThreadsToday()`: no definition, and Find Usages misses this call. `Auth::user()` returns `Authenticatable`. | Server limit. The same fix as above (IDE helper stubs) helps. |
| php / compl-class-unimported | `new ArticleRequ` gives 29 items, only imported names. `App\Http\Requests\ArticleRequest` is not in the list. | Phpactor setting or limit. Not examined. Compare with Intelephense (see `docs/php-servers.md` on the php-server-eval branch). |
| php / diag-clean-model | Phpactor publishes no diagnostics for a file that the client opens in the first seconds or together with other files (5 files opened in 0.4 s: none got diagnostics until it changed). When `Thread.php` opens alone, the diagnostics come in 1 s. | Server behavior. In the IDE: after a restart with several open editors, PHP files show no problems until the user types. Not verified in the IDE. |

Two more problems showed only in the runner, not in the IDE path, and the runner now avoids them:

- vtsls 0.3.0 crashes (exit 1, `Debug Failure. Bad line number` in tsserver 5.9.3) when a client sends a full-text
  `didChange` for some files. LSP4IJ sends incremental changes, so the IDE is probably not affected.
- Roslyn LS formatting removes a UTF-8 byte order mark when the client puts it in the document text. An editor does not
  put it in the text, so the IDE is not affected.

The earlier small-sample results stay true: the definitions into libraries work for all four servers (GOROOT, Go
module cache, NuGet metadata as source, `vendor/`, `node_modules`).

## IDE level (LSP4IJ)

`tools/quality/ide/kotlin/dev/restudio/quality/LspQualityIdeTest.kt` runs the definition, references, hover and
completion cases of a suite through LSP4IJ (`LSPFileSupport`) and the plugin in a heavy platform test. The project
directory is the real project. Each file opens in an editor. A case with `type` types the text into the document (LSP4IJ
sends `didChange`) and removes it after the request. Before the cases, the runner waits as the probe does: the `ready`
definition gives a location, then no `$/progress` task runs (up to `settleMs`). The go and web modules compile the
runner into their tests (`sourceSets.test`). The test fails for a failed case that is not in `baseline.json`.

```
./gradlew :go:test -Prestudio.quality=true --tests '*GoQualityIdeTest*'
./gradlew :web:test -Prestudio.quality=true --tests '*WebQualityIdeTest*'
```

The results go to `.quality/go-ide.json` and `.quality/web-ide.json`.

### Results (10 December 2026)

| Suite | Cases at the IDE level | Pass | Probe result for the same cases | Ready + settle | All cases |
|---|---|---|---|---|---|
| go (gopls) | 18 (8 definition, 4 references, 2 hover, 4 completion) | 18 | 18 | 1.8 s | 2.3 s |
| web (vtsls) | 16 (7 definition, 3 references, 2 hover, 4 completion) | 16 | 16 | 2.5 s | 0.9 s |

Differences between the IDE and the probe:

- Pass or fail: none. The targets (file and line), the reference counts and files, the hover text and the completion
  labels are the same.
- The IDE results give 0-based lines (LSP4IJ `Location`), the probe gives 1-based lines.
- Time per request: the IDE level is slower, usually 2 to 10 times (for example `refs-parseoptions` 415 ms against
  43 ms, `def-module-cache` 1277 ms against 45 ms: the first open of a module cache file in the VFS). One run each, not
  a benchmark.
- Without the ready wait, vtsls answers from its syntax server while it loads the project. Then 11 of the 16 web cases
  fail (definitions go to the import line, hover shows `(loading...)`). The probe has the same wait. A user can see this
  in the first seconds after the project opens.

Not covered at the IDE level: the other case kinds (rename, diagnostics, formatting, signature help, symbols, type
definition, implementation), the dotnet and php suites.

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

## Not checked

- The IDE level for the dotnet and php suites, and for the case kinds other than definition, references, hover and
  completion (see "IDE level"). Thus the rename preview and the library edit filter are not in these numbers.
- Other servers of the same plugins: csharp-ls, Intelephense, `tsc --lsp`, Vue, Angular, Tailwind, ESLint.
- A second run of each case for flakiness, except `diag-clean-model` (fails in 2 of 2 full runs, passes alone).
- Large files for .NET and web: the projects have none.
