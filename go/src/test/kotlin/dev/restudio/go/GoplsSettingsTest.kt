package dev.restudio.go

import com.google.gson.JsonObject
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.go.lsp.GoplsLanguageClient
import dev.restudio.go.settings.GoSettings
import dev.restudio.go.settings.GoplsAnalysis
import org.eclipse.lsp4j.ConfigurationItem
import org.eclipse.lsp4j.ConfigurationParams
import java.util.concurrent.TimeUnit

class GoplsSettingsTest : BasePlatformTestCase() {
  private lateinit var settings: GoSettings

  override fun setUp() {
    super.setUp()
    settings = GoSettings.getInstance(project)
    settings.loadState(GoSettings.Options())
  }

  override fun tearDown() {
    try {
      settings.loadState(GoSettings.Options())
    }
    finally {
      super.tearDown()
    }
  }

  /** gopls asks for `{"section": "gopls"}`, as the probe case gopls-analyses records. */
  private fun answer(): JsonObject {
    val client = GoplsLanguageClient(project)
    val item = ConfigurationItem().apply { section = "gopls" }
    val result = client.configuration(ConfigurationParams(listOf(item))).get(10, TimeUnit.SECONDS)
    return result.single() as JsonObject
  }

  fun `test the default settings enable staticcheck and the chosen analyzers`() {
    val gopls = answer()
    assertTrue(gopls["staticcheck"].asBoolean)
    val analyses = gopls["analyses"].asJsonObject
    assertEquals(setOf("unusedparams", "shadow", "nilness", "unusedwrite"), analyses.keySet())
    assertTrue(analyses["unusedparams"].asBoolean)
    assertFalse(analyses["shadow"].asBoolean)
    assertTrue(analyses["nilness"].asBoolean)
    assertTrue(analyses["unusedwrite"].asBoolean)
  }

  fun `test the client sends the values of the settings page`() {
    settings.staticcheck = false
    settings.setEnabled(GoplsAnalysis.SHADOW, true)
    settings.setEnabled(GoplsAnalysis.NILNESS, false)
    val gopls = answer()
    assertFalse(gopls["staticcheck"].asBoolean)
    val analyses = gopls["analyses"].asJsonObject
    assertTrue(analyses["shadow"].asBoolean)
    assertFalse(analyses["nilness"].asBoolean)
  }

  fun `test the settings keep their values in the state`() {
    settings.setEnabled(GoplsAnalysis.UNUSEDWRITE, false)
    assertFalse(settings.golangciLintOnSave)
    settings.golangciLintOnSave = true
    val copy = GoSettings()
    copy.loadState(settings.state)
    assertFalse(copy.isEnabled(GoplsAnalysis.UNUSEDWRITE))
    assertTrue(copy.golangciLintOnSave)
  }
}
