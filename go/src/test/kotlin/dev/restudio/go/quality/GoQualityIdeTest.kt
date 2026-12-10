package dev.restudio.go.quality

import dev.restudio.quality.LspQualityIdeTest

/**
 * Runs the cases of `tools/quality/suites/go.json` through LSP4IJ and the Go plugin (gopls).
 *
 * `./gradlew :go:test -Prestudio.quality=true --tests '*GoQualityIdeTest*'` (needs `tools/quality/fetch.sh go-fzf`).
 */
class GoQualityIdeTest : LspQualityIdeTest() {
  override val suiteName: String = "go"

  fun `test the go cases give the same results through LSP4IJ`() = runSuite()
}
