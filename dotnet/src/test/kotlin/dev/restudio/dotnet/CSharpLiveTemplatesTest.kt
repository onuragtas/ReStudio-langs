package dev.restudio.dotnet

import com.intellij.codeInsight.template.impl.TemplateManagerImpl
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class CSharpLiveTemplatesTest : BasePlatformTestCase() {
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
    assertEquals("prop", expand("main.go", "<here>", "prop"))
  }

  fun `test prop expands`() {
    assertEquals("public int MyProperty { get; set; }", expand("Program.cs", "<here>", "prop"))
  }

  fun `test ctor expands`() {
    assertEquals("class Program\n{\n    public Program()\n    {\n        \n    }\n}\n", expand("Program.cs", "class Program\n{\n    <here>\n}\n", "ctor"))
  }

  fun `test foreach expands`() {
    assertEquals("foreach (var item in )\n{\n    \n}", expand("Program.cs", "<here>", "foreach"))
  }

  fun `test cw expands`() {
    assertEquals("Console.WriteLine();", expand("Program.cs", "<here>", "cw"))
  }
}
