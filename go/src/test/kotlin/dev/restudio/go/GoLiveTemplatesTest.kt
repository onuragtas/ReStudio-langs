package dev.restudio.go

import com.intellij.codeInsight.template.impl.TemplateManagerImpl
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class GoLiveTemplatesTest : BasePlatformTestCase() {
  override fun setUp() {
    super.setUp()
    TemplateManagerImpl.setTemplateTesting(testRootDisposable)
  }

  /** Types [abbreviation] in [fileName], expands it with Tab and accepts the default values. */
  private fun expand(fileName: String, before: String, abbreviation: String): String {
    myFixture.configureByText(fileName, before.replace("<here>", "$abbreviation<caret>"))
    myFixture.performEditorAction(IdeActions.ACTION_EXPAND_LIVE_TEMPLATE_BY_TAB)
    WriteCommandAction.runWriteCommandAction(project) {
      TemplateManagerImpl.getTemplateState(myFixture.editor)?.gotoEnd(false)
    }
    return myFixture.editor.document.text
  }

  fun `test a template does not expand in a file of other language`() {
    assertEquals("iferr", expand("Program.cs", "<here>", "iferr"))
  }

  fun `test iferr expands`() {
    assertEquals("func f() error {\n\tif err != nil {\n\t\treturn err\n\t}\n\t\n}\n", expand("main.go", "func f() error {\n\t<here>\n}\n", "iferr"))
  }

  fun `test for expands`() {
    assertEquals("for  {\n\t\n}", expand("main.go", "<here>", "for"))
  }

  fun `test fori expands`() {
    assertEquals("for i := 0; i < ; i++ {\n\t\n}", expand("main.go", "<here>", "fori"))
  }

  fun `test forr expands`() {
    assertEquals("for i, v := range  {\n\t\n}", expand("main.go", "<here>", "forr"))
  }

  fun `test main expands`() {
    assertEquals("func main() {\n\t\n}", expand("main.go", "<here>", "main"))
  }
}
