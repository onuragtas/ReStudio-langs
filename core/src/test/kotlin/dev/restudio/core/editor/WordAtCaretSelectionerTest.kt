package dev.restudio.core.editor

import com.intellij.testFramework.fixtures.BasePlatformTestCase

class WordAtCaretSelectionerTest : BasePlatformTestCase() {
  /** The ranges that the handler gives at the `|` mark. The file is plain text, so there is no step for the line. */
  private fun ranges(code: String): List<String> {
    val offset = code.indexOf('|')
    val text = code.removeRange(offset, offset + 1)
    val file = myFixture.configureByText("a.txt", text)
    return WordAtCaretSelectioner().select(file.findElementAt(0)!!, text, offset, myFixture.editor).map { it.substring(text) }
  }

  fun `test the word at the caret`() {
    assertEquals(listOf("findUser"), ranges("public function find|User(int \$id)"))
    assertEquals(listOf("comment"), ranges("// a comm|ent here"))
    assertEquals(listOf("comment"), ranges("// a comment| here"))
    assertEquals(listOf("\$id"), ranges("f(\$i|d, 2)"))
    assertEquals(listOf("\$id"), ranges("f(|\$id, 2)"))
    assertEquals(emptyList<String>(), ranges("a  |=  b"))
  }
}
