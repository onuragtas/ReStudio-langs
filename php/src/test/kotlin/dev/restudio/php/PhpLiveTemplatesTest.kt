package dev.restudio.php

import com.intellij.codeInsight.template.impl.TemplateManagerImpl
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class PhpLiveTemplatesTest : BasePlatformTestCase() {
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
    assertEquals("fore", expand("main.go", "<here>", "fore"))
  }

  fun `test fore expands`() {
    assertEquals("<?php\nforeach (\$items as \$item) {\n    \n}", expand("index.php", "<?php\n<here>", "fore"))
  }

  fun `test forek expands`() {
    assertEquals("<?php\nforeach (\$items as \$key => \$value) {\n    \n}", expand("index.php", "<?php\n<here>", "forek"))
  }

  fun `test fn expands`() {
    assertEquals("<?php\nfn() => ", expand("index.php", "<?php\n<here>", "fn"))
  }

  fun `test fnc expands`() {
    assertEquals("<?php\nfunction ()\n{\n    \n}", expand("index.php", "<?php\n<here>", "fnc"))
  }
}
