package dev.restudio.php

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.restudio.php.lsp.PhpClientFeatures
import dev.restudio.php.settings.PhpSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phpactor reads `language_server.diagnostic_ignore_codes` from the initialization options (LSP probe, case phpactor-ignore-codes). */
class PhpDiagnosticsSettingsTest {
  @Test
  fun `the ignored codes go to the initialization options`() {
    assertEquals(
      JsonParser.parseString("""{"language_server.diagnostic_ignore_codes":["worse.undefined_variable","worse.missing_return_type"]}"""),
      PhpClientFeatures.phpactorOptions(null, listOf("worse.undefined_variable", "worse.missing_return_type")),
    )
  }

  @Test
  fun `the other initialization options stay`() {
    val options = JsonObject().apply { addProperty("language_server_phpstan.enabled", true) }
    val result = PhpClientFeatures.phpactorOptions(options, listOf("worse.undefined_variable")) as JsonObject
    assertEquals(true, result["language_server_phpstan.enabled"].asBoolean)
    assertEquals("worse.undefined_variable", result["language_server.diagnostic_ignore_codes"].asJsonArray[0].asString)
  }

  @Test
  fun `no ignored code keeps the options unchanged`() {
    val options = JsonObject()
    assertSame(options, PhpClientFeatures.phpactorOptions(options, emptyList()))
    assertNull(PhpClientFeatures.phpactorOptions(null, emptyList()))
  }

  @Test
  fun `the settings split the text of the settings page`() {
    val settings = PhpSettings()
    settings.state.ignoredDiagnosticCodes = "worse.undefined_variable, worse.missing_return_type  worse.undefined_variable"
    assertEquals(listOf("worse.undefined_variable", "worse.missing_return_type"), settings.ignoredDiagnosticCodes)
  }

  @Test
  fun `a Laravel project ignores the missing members by default`() {
    assertEquals(listOf("worse.undefined_variable", "worse.missing_member"), PhpClientFeatures.ignoredCodes(listOf("worse.undefined_variable"), true))
    assertEquals(listOf("worse.missing_member"), PhpClientFeatures.ignoredCodes(listOf("worse.missing_member"), true))
    assertEquals(listOf("worse.undefined_variable"), PhpClientFeatures.ignoredCodes(listOf("worse.undefined_variable"), false))
    assertTrue(PhpSettings().laravelIgnoreMissingMember)
  }
}
