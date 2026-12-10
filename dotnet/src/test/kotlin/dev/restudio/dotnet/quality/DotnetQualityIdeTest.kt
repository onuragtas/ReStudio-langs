package dev.restudio.dotnet.quality

import dev.restudio.quality.LspQualityIdeTest

/**
 * Runs the cases of `tools/quality/suites/dotnet.json` through LSP4IJ and the dotnet plugin (Roslyn LS).
 *
 * `./gradlew :dotnet:test -Prestudio.quality=true --tests '*DotnetQualityIdeTest*'` (needs `tools/quality/fetch.sh dotnet-cleanarch`).
 */
class DotnetQualityIdeTest : LspQualityIdeTest() {
  override val suiteName: String = "dotnet"

  fun `test the dotnet cases give the same results through LSP4IJ`() = runSuite()
}
