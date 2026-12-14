# Data plugin UI tests

These tests start a real IDE with the built data plugin and click through the main screens.
They use IDE Starter and UI Driver (`TestFrameworkType.Starter`).

## Run

```
export JAVA_HOME=/opt/homebrew/opt/openjdk@25
./gradlew :data:uiTest --no-build-cache
./gradlew :data:uiTest --no-build-cache -Prestudio.data.docker=true   # also the Docker tests
./gradlew :data:uiTest --no-build-cache --tests 'dev.restudio.data.ui.TableUiTest'
```

`:data:test` does not run them.

## How it works

- The IDE is a copy of the local fork build `~/.restudio-dev/ide/IntelliJ IDEA OSS.app`.
  Set `-Prestudio.uiTest.idePath=<path to the .app>` to use another build.
  Starter copies the app into `build/ui-test/out/ide-tests/cache/builds` and gives it its own config, system and plugin folders.
  The dev IDE (`runFork`) is not touched.
- The test writes the connections into `options/restudio-data.xml` of the test config before the start.
  It also sets the password safe to "in memory", so the IDE does not open the macOS keychain.
- The robot posts input events into the IDE event queue (`-Ddriver.robot.use.input.events=true`).
  The real mouse does not move, so the tests can run while the IDE window is in the background.
- The keyboard needs a focused window. Thus the tests set the text of the fields through the driver and do not type. Only `ShortcutUiTest` presses keys: unlock the screen, and do not use the computer while it runs.
- The SQLite file is made by the test. The test reads the file to check the writes of the IDE.

## Output

- Test report: `build/reports/tests/uiTest/index.html`.
- IDE log, UI hierarchy (`ui-hierarchy/ui.html`) and the screenshots of each test:
  `build/ui-test/out/ide-tests/tests/IC-locally-installed-ide/<test>/.../log/`.
- A failure also saves pictures under `build/ui-test/screenshots/<test>/`. The IDE paints `window.png` itself.
  On macOS `full_screen.png` shows the IDE only when the Java process has the "Screen Recording" permission.

## Reference pictures

`LayoutUiTest` compares three screens with `src/uiTest/resources/reference/<mac|linux|windows>/<name>.png`.
The IDE paints the component into a picture, so other windows do not change the result.
The test ignores the parts that change: a duration, the border with the project color, and the parts that show the
window focus (the editor tab and the OK button).

- A test fails when more than 0.05 % of the pixels differ. It saves `<name>.png` and `<name>-diff.png` under
  `build/ui-test/screenshots/reference-<os>/`. The different pixels are red.
- When the screen changed on purpose, check the new picture and copy it over the reference.
- Without a reference for the operating system, the test only saves the picture. There are no references for Linux and
  Windows yet. To add them, check the pictures of a run and copy them.

## Scenarios

| Class | What it checks |
|---|---|
| `TableUiTest` | Add a SQLite connection through the dialog, expand the tree. Open a table, filter with WHERE, add a row and submit. |
| `ConsoleUiTest` | Run a query in the console, pin the result tab, run a second query into a new tab, show a cell in the value panel. |
| `SearchUiTest` | Search Everywhere, "Database" tab: find a table and open it. |
| `SafetyUiTest` | A PROD connection shows the banner. A write asks for confirmation; "No" keeps the data. |
| `SchemaUiTest` | New Table dialog creates a table. Show DDL opens the DDL. |
| `RedisUiTest` | Docker only. The key editor of a hash: add a field, set the TTL. |
| `LayoutUiTest` | In an 800 px window, the filter fields, the page controls, the Redis key actions and "Test Connection" stay visible. It compares the data editor, the connection dialog and the Redis key editor with the reference pictures. |
| `TypesUiTest` | The cell editors by type: the list of a boolean, the calendar of a date, and a number that does not fit. The bad number stops the submit. |
| `FieldTypesUiTest` | Docker only. The list dialog of a PostgreSQL array. A changed MongoDB field and a changed Elasticsearch field keep their types, and a bad value stops the submit. |
| `FilterAndLogUiTest` | The folders of a table, the filter box above the tree, and the "Query Log" tool window after a table opens. With Docker, the filter also finds a new Redis key. |
| `SourcesUiTest` | Docker only. Kafka shows its topics, and the legacy MongoDB driver opens a collection of MongoDB 3.6. |
