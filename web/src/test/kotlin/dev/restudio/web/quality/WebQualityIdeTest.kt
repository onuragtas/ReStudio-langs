package dev.restudio.web.quality

import dev.restudio.quality.LspQualityIdeTest

/**
 * Runs the cases of `tools/quality/suites/web.json` through LSP4IJ and the web plugin (vtsls).
 *
 * `./gradlew :web:test -Prestudio.quality=true --tests '*WebQualityIdeTest*'` (needs `tools/quality/fetch.sh web-bulletproof`).
 */
class WebQualityIdeTest : LspQualityIdeTest() {
  override val suiteName: String = "web"

  fun `test the web cases give the same results through LSP4IJ`() = runSuite()
}
