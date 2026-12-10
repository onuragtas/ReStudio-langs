package dev.restudio.core.lsp

import com.intellij.application.options.CodeStyle
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.editorconfig.Utils
import org.editorconfig.configmanagement.extended.EditorConfigCodeStyleSettingsModifier
import org.eclipse.lsp4j.FormattingOptions

/**
 * Makes sure that the formatting requests get the indent of `.editorconfig`, also when no editor shows the file.
 */
class CodeStyleFormattingFeatureTest : BasePlatformTestCase() {
  override fun setUp() {
    super.setUp()
    // The EditorConfig plugin does not change the code style in tests by default.
    CodeStyle.dropTemporarySettings(project)
    EditorConfigCodeStyleSettingsModifier.Handler.setEnabledInTests(true)
    Utils.isEnabledInTests = true
    Utils.setFullIntellijSettingsSupportEnabledInTest(true)
  }

  override fun tearDown() {
    try {
      Utils.setFullIntellijSettingsSupportEnabledInTest(false)
      Utils.isEnabledInTests = false
      EditorConfigCodeStyleSettingsModifier.Handler.setEnabledInTests(false)
    }
    catch (e: Throwable) {
      addSuppressedException(e)
    }
    finally {
      super.tearDown()
    }
  }

  fun `test the client features of the language servers use the code style`() {
    assertInstanceOf(TracingClientFeatures().formattingFeature, CodeStyleFormattingFeature::class.java)
  }

  fun `test two spaces from editorconfig`() {
    myFixture.addFileToProject("spaces/.editorconfig", "root = true\n\n[*]\nindent_style = space\nindent_size = 2\n")
    for (extension in EXTENSIONS) {
      val options = options("spaces/main.$extension")
      assertEquals(extension, 2, options.tabSize)
      assertTrue(extension, options.isInsertSpaces)
    }
  }

  fun `test tabs from editorconfig`() {
    myFixture.addFileToProject("tabs/.editorconfig", "root = true\n\n[*]\nindent_style = tab\ntab_width = 8\n")
    for (extension in EXTENSIONS) {
      val options = options("tabs/main.$extension")
      assertEquals(extension, 8, options.tabSize)
      assertFalse(extension, options.isInsertSpaces)
    }
  }

  fun `test a section for one extension`() {
    myFixture.addFileToProject(
      "mixed/.editorconfig",
      "root = true\n\n[*]\nindent_style = space\nindent_size = 4\n\n[*.go]\nindent_style = tab\ntab_width = 4\n",
    )
    val go = options("mixed/main.go")
    assertFalse(go.isInsertSpaces)
    val typeScript = options("mixed/main.ts")
    assertEquals(4, typeScript.tabSize)
    assertTrue(typeScript.isInsertSpaces)
  }

  private fun options(path: String): FormattingOptions {
    val file = myFixture.addFileToProject(path, "")
    // No editor shows the file, as in Actions on Save. LSP4IJ alone sends no indent then.
    return CodeStyleFormattingFeature().getFormattingOptions(file, null)
  }

  private companion object {
    // Go, C#, PHP and TypeScript: the languages where the language server formats the file.
    val EXTENSIONS = listOf("go", "cs", "php", "ts")
  }
}
