package dev.restudio.web

import com.google.gson.Gson
import dev.restudio.web.debug.JsEvaluation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JsEvaluationTest {
  @Test
  fun `only an error of the parser runs the text again`() {
    assertTrue(JsEvaluation.isParserError("Uncaught SyntaxError: Missing initializer in const declaration"))
    assertTrue(JsEvaluation.isParserError("Uncaught EvalError: Identifier 'f' cannot be declared with 'var' in current evaluation scope, consider trying 'let' instead"))
    assertFalse(JsEvaluation.isParserError("Uncaught Error: x"))
    assertFalse(JsEvaluation.isParserError("Uncaught SyntaxError: Unexpected token 'a', \"abc\" is not valid JSON"))
  }

  @Test
  fun `the text is a string in the new expression`() {
    val text = "const a: string = \"b\\n\""
    val literal = JsEvaluation.wrap(text).substringAfterLast("})(").removeSuffix("))")
    assertEquals(text, Gson().fromJson(literal, String::class.java))
  }
}
