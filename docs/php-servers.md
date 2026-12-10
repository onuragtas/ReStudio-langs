# PHP language servers on a Laravel project

Measured on 10 December 2026. Plan item: Faz 8, "PHP: Phpactor'un definition ve completion kalitesini Laravel projesinde ölç".

## Recommendation

**Keep Phpactor as the default server. Keep Intelephense as the option.**

- In the free mode, Intelephense does not have rename, code actions, go to implementation and go to type definition
  (see "Capabilities" below). The IDE uses these features with Phpactor (rename with the `vendor/` filter,
  the rename preview, import quick fixes). If Intelephense becomes the default, these features stop for the default user.
- On the 60 checks, the two servers get the same score with the default settings: 44 of 60 each.
- Intelephense is better on facades, on the time until it is ready, on the request latency and on false alarms.
  Phpactor is better on memory and on complete completion lists, and it runs in a Docker container.
- The data does not clearly say that Intelephense is better. Thus the default does not change.

The largest gaps are the same for the two servers: Eloquent scopes, static builder calls on a model, view names
and route names. A server change does not fix them. See "Follow-up work".

## Setup

| Item | Value |
|---|---|
| Project | [laravelio/laravel.io](https://github.com/laravelio/laravel.io) at `bc2bc721ae8ccc25d6b3b4e11cf2ae863628b32b` (2026-12-10), Laravel 13, PHP 8.5 |
| Size | 205 PHP files in `app/`; `vendor/`: 75 packages, 23 626 PHP files, 251 MB (Phpactor indexed 24 780 PHP files) |
| Dependencies | `composer install --no-scripts --ignore-platform-reqs` with Composer 2.11.1 and PHP 8.5.12 (Homebrew), from `composer.lock` |
| Phpactor | 2026.10.07.0, the pinned PHAR of `PhpTools.PHPACTOR`, with `php` 8.5.12. No `.phpactor.json`, default settings |
| Intelephense | 1.18.5 from npm, the pinned version of `PhpTools.INTELEPHENSE`, free mode (no licence key), default settings |
| Client | `tools/lsp-probe/php-compare.mjs` with `tools/lsp-probe/php-laravel-cases.json` |
| Machine | Apple Silicon Mac. Other sessions ran builds at the same time: load average 17 to 90. The times have much noise |

Each run starts with an empty cache directory (a cold index), except the runs that are marked "warm".
"Ready" is the time from the start until a definition of `Str::uuid` points into `vendor/`.
"Index end" is the time until the last `$/progress` report of the server ends.

To run it again:

```
mkdir -p testdata/real && git clone https://github.com/laravelio/laravel.io testdata/real/laravelio
git -C testdata/real/laravelio checkout bc2bc721ae8ccc25d6b3b4e11cf2ae863628b32b
(cd testdata/real/laravelio && composer install --no-scripts --ignore-platform-reqs)
cd tools/lsp-probe
node php-compare.mjs php-laravel-cases.json phpactor ../../testdata/real/laravelio ../../.lsp-traces/php > phpactor.json
INTELEPHENSE=<path>/node_modules/.bin/intelephense node php-compare.mjs php-laravel-cases.json intelephense ../../testdata/real/laravelio ../../.lsp-traces/php > intelephense.json
```

`WARM=1` keeps the index of the last run. `DIAG_WAIT_MS` changes the wait for diagnostics.
`testdata/real/` is in `.gitignore`.

## Results

### Checks (after the index)

The result is the same in each run after the index (4 runs of each server, cold and warm). The first run had an incorrect expected file for D18; the table uses the corrected check.

| Group | Checks | Phpactor | Intelephense | Intelephense, `completion.maxItems` 2000 |
|---|---:|---:|---:|---:|
| Definition: own code | 10 | 10 | 10 | 10 |
| Definition: vendor | 8 | 7 | 8 | 8 |
| Definition: facades | 4 | 0 | 4 | 4 |
| Definition: helpers and their arguments | 7 | 5 | 5 | 5 |
| Definition: Eloquent magic | 3 | 0 | 0 | 0 |
| Completion: Eloquent | 9 | 5 | 2 | 4 |
| Completion: facades | 6 | 6 | 5 | 6 |
| Completion: framework | 7 | 6 | 5 | 7 |
| Hover | 6 | 5 | 5 | 5 |
| **Total** | **60** | **44** | **44** | **49** |

Phpactor before the end of its index (one run, checks at 6 s): **33 of 60**. See "Time until ready".

### Checks that give different results

| Check | Phpactor | Intelephense |
|---|---|---|
| `Cache::remember`, `Auth::user`, `Route::get`, `Gate::policy` (definition) | goes to the line `class Cache extends Facade` | goes to the `@method` line of the method on the facade |
| `$request->whenFilled()` (method of the trait `InteractsWithData`) | no result | correct |
| `new Fluen` (class that is not imported) | `Fluent` is not in the list | correct |
| Hover on `Thread::feedPaginated` | shows the incorrect docblock type `Thread[]` | shows the declared type `Paginator` |
| Hover on the scope call `User::moderators()` | "method moderators", no other data | empty |
| `Thread::query()->` | has `orderBy` (it follows `@mixin` to the query builder) | no `orderBy` |
| `$thread->`, `$thread->tagsRelation()->`, `DB::`, `$request->`, `now()->` | all items (up to 1 057) | only the first 100 items (`isIncomplete: true`), thus `save`, `attach`, `transaction`, `whenFilled`, `addDay` are not in the first list. With `maxItems` 2000, all are there |

With `isIncomplete: true`, a client must ask again when the user types more letters, and then it gets the other items.
Thus the limit of 100 items has an effect mostly on the first list. This measurement did not examine how LSP4IJ
uses `isIncomplete`.

### Checks that fail on both servers

| Check | Why |
|---|---|
| `User::moderators()`, `->resolved()` (local scopes `scopeX`) | Laravel calls them through `__call`. Neither server knows the `scope` prefix |
| `Tag::orderBy(...)`, `Thread::where(...)->`, `Thread::` (static builder calls) | The `Model` class has no `@mixin Builder`. Laravel calls them through `__callStatic` |
| `view('forum.overview')` to the Blade file, `route('forum')` to `routes/web.php` | The two servers do not know about Laravel view names and route names |

### Time until ready, memory, latency

| Measurement | Phpactor | Intelephense |
|---|---|---|
| Cold: ready (vendor class) | 5.8 s, 11.8 s, 14.1 s | 8.5 s, 15.2 s, 181 s (load average about 90) |
| Cold: index end (global functions work) | 66 s, 87 s, 110 s | 12.7 s, 20.0 s, 213 s (load average about 90) |
| Warm restart: ready | 3.5 s, 5.9 s | 1.5 s |
| Memory, peak during a cold index | 953 MB, 1 104 MB, 1 450 MB | 1 129 MB, 1 315 MB, 1 330 MB |
| Memory, after the cold index | 187 to 197 MB | 1 084 to 1 308 MB |
| Memory, warm restart (peak) | 347 MB, 348 MB | 656 MB |
| Request latency, median (60 requests) | 32 to 74 ms | 2 to 3 ms |
| Request latency, 95th percentile | 222 to 522 ms | 26 to 33 ms |

Memory is the RSS sum of the server process and its child processes, read with `ps` each 250 ms.

Phpactor finds classes through the Composer autoloader before its index is complete. It finds functions only through
its index. Before the end of the index, all the global helpers fail: `view()`, `route()`, `redirect()`, `now()`,
`abort_if()`, `collect()` and the `autoload.files` helper `canonical()`. Completion on their results fails too. In this
time, Phpactor also reports `Function "app" not found` and `Function "route" not found` (6 errors in `resources/helpers.php`).
This is the "view() Function not found" false alarm that the plan records for Faz 5. On a new project it lasts
60 to 110 s on this machine. After a restart with the index on the disk, it lasts some seconds.

### Diagnostics

Ten files of the application are open (the controller, 3 models, a provider, `routes/web.php`, a job, a policy, a second
controller, `resources/helpers.php`). The application is in production. Thus each error is a false alarm, unless the
table says other.

| Server | Result |
|---|---|
| Phpactor, cold, after the index (2 runs) | `ThreadsController.php` only: 8 errors and 4 warnings. 6 errors are Eloquent magic (`resolved`, `unresolved`, `orderBy`, `mostSolutionsInLastDays`, `moderators` ×2). 2 errors are a method of `User` on the `Authenticatable` that `Auth::user()` returns. 4 warnings ask for a return type. The other 9 files: an empty list or no publish in 60 s |
| Phpactor, warm (2 runs, one with a wait of 180 s) | No diagnostics in the 10 files |
| Phpactor, cold, before the index | 6 errors `Function "app"/"route" not found` in `resources/helpers.php` |
| Intelephense (each run, the same result) | 7 errors: 4 are a method of `User` on `Authenticatable` (`hasTooManyThreadsToday` ×2, `isAdmin`, `isModerator`), 2 are `url()` on the `Filesystem` contract of `Storage::disk()`, 1 is correct (`route_to_reply_able()` does not return a value on all paths). Also 5 info and 2 hints: 3 correct "documented type is not compatible" (the docblocks say `Thread[]`), 2 correct unused variables, 2 "no type information" |

Phpactor gave different diagnostics for the same files in different runs. This measurement does not explain why.

### Capabilities

From the `initialize` result:

| Feature | Phpactor | Intelephense (free mode) |
|---|---|---|
| Completion, hover, definition, references, signature help, document and workspace symbols, highlight | yes | yes |
| Rename | yes | no (licence) |
| Code actions (import class, generate method and others) | yes | no (licence) |
| Go to implementation, go to type definition | yes | no (licence) |
| Selection range | yes | no |
| Formatting | no | yes |
| Runs in the Docker container of the project (`PhpDocker`) | yes | no |
| Needs on this computer | PHP (or the static PHP of `PhpTools.PHP_RUNTIME`) | Node.js |
| Licence | MIT | proprietary, free mode without a key |

## Follow-up work

1. Laravel magic, for the two servers: generate stubs with `barryvdh/laravel-ide-helper` (`_ide_helper.php`,
   `_ide_helper_models.php`) or give the same stubs from the plugin. The stubs add `@method` for scopes and
   `@mixin Builder` for models. This measurement did not try it. Later result (`docs/quality.md`):
   `ide-helper:generate` and `ide-helper:meta` do not remove the false `worse.missing_member` errors in Phpactor.
   The plugin ignores this code in Laravel projects.
2. Phpactor facades: a definition on `Cache::remember` goes to the facade class. The plugin can follow the
   `@method` tag of the facade, or the `getFacadeAccessor()` binding.
3. Phpactor, before the end of the first index: show the index state in the LSP status widget, and do not show
   `Function not found` until the index is complete.
4. Phpactor diagnostics: examine why the same file gets different diagnostics in different runs, and think about
   turning off `worse.missing_member` on `Illuminate\Database\Eloquent\Builder` and models. Cause found
   (`docs/quality.md`, diag-clean-model): Phpactor discards a lint when another document comes. The plugin lints
   these files again (`PhpactorRelint`).
5. Intelephense as the option: send `intelephense.completion.maxItems` with a larger value, so that the first
   completion list is complete.

## What this measurement did not check

- References, rename, formatting, code actions and signature help were not compared.
- Blade files and Livewire components were not opened.
- Intelephense with a licence key (premium mode) was not measured.
- The times come from a machine with a high load from other processes. Run it again on a quiet machine before
  you use the times for a decision.
- The checks ran in the probe client, not in the IDE. LSP4IJ can send other settings and capabilities.
