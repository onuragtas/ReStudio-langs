package dev.restudio.php.quality

import dev.restudio.quality.LspQualityIdeTest

/**
 * Runs the cases of `tools/quality/suites/php.json` through LSP4IJ and the php plugin (Phpactor).
 *
 * `./gradlew :php:test -Prestudio.quality=true --tests '*PhpQualityIdeTest*'` (needs `tools/quality/fetch.sh php-laravelio`).
 */
class PhpQualityIdeTest : LspQualityIdeTest() {
  override val suiteName: String = "php"

  fun `test the php cases give the same results through LSP4IJ`() = runSuite()
}
