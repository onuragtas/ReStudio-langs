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
- The keyboard needs a focused window. Thus the tests set the text of the fields through the driver and do not type.
- The SQLite file is made by the test. The test reads the file to check the writes of the IDE.

## Output

- Test report: `build/reports/tests/uiTest/index.html`.
- IDE log, UI hierarchy (`ui-hierarchy/ui.html`) and the screenshots of each test:
  `build/ui-test/out/ide-tests/tests/IC-locally-installed-ide/<test>/.../log/`.
- A failure also saves a screenshot under `build/ui-test/screenshots/<test>/`.
  On macOS the screenshot shows the IDE only when the Java process has the "Screen Recording" permission.

## Scenarios

| Class | What it checks |
|---|---|
| `TableUiTest` | Add a SQLite connection through the dialog, expand the tree. Open a table, filter with WHERE, add a row and submit. |
| `ConsoleUiTest` | Run a query in the console, pin the result tab, run a second query into a new tab, show a cell in the value panel. |
| `SearchUiTest` | Search Everywhere, "Database" tab: find a table and open it. |
| `SafetyUiTest` | A PROD connection shows the banner. A write asks for confirmation; "No" keeps the data. |
| `SchemaUiTest` | New Table dialog creates a table. Show DDL opens the DDL. |
| `RedisUiTest` | Docker only. The key editor of a hash: add a field, set the TTL. |
| `SourcesUiTest` | Docker only. Kafka shows its topics, and the legacy MongoDB driver opens a collection of MongoDB 3.6. |
