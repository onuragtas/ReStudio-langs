package dev.restudio.core.dap

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The values are answers of the real debug adapters. */
class ValueTextTest {
  @Test
  fun `the byte array types of the languages`() {
    for (type in listOf("byte[]", "[]uint8", "[4]uint8", "encoding/json.RawMessage", "Buffer", "Uint8Array", "System.Collections.Generic.List<byte>", "Uint8List")) {
      assertTrue(type, ValueText.isBytes(type))
    }
    for (type in listOf("int[]", "[]int", "string", "byte", "byte[][]", "", null)) assertFalse("$type", ValueText.isBytes(type))
  }

  @Test
  fun `an empty array has no text`() {
    for (value in listOf("{byte[0]}", "null", "[]uint8 len: 0, cap: 0, []", "[]uint8 len: 0, cap: 0, nil")) assertTrue(value, ValueText.isEmptyBytes(value))
    for (value in listOf("{byte[73]}", "[]uint8 len: 10, cap: 10, [1]", "Buffer(7) [123]")) assertFalse(value, ValueText.isEmptyBytes(value))
  }

  @Test
  fun `the elements of an array`() {
    assertEquals(1 to 34.toByte(), ValueText.element("[1]", "34"))
    assertEquals(62 to 121.toByte(), ValueText.element("[62]", "121 = 0x79"))
    assertEquals(0 to 200.toByte(), ValueText.element("0", "200"))
    assertNull(ValueText.element("string()", "\"abc\""))
    assertNull(ValueText.element("byteLength", "7"))
    assertNull(ValueText.element("[0]", "1000"))
  }

  @Test
  fun `the escapes of a string`() {
    assertEquals("line \"one\"\n\ttwo\\ é", ValueText.unquote("\"line \\\"one\\\"\\n\\ttwo\\\\ \\u00e9\"", true)!!.text)
    assertEquals("a\nb", ValueText.unquote("`a\nb`", true)!!.text)
    // Go prints the two bytes of a character that a slice cuts.
    assertEquals("ç", ValueText.unquote("\"\\xc3\\xa7\"", true)!!.text)
    // PHP prints the characters as they are.
    assertEquals("C:\\new", ValueText.unquote("\"C:\\new\"", false)!!.text)
    assertNull(ValueText.unquote("42", true))
    assertNull(ValueText.unquote("\"", true))
  }

  @Test
  fun `Delve tells how much it left out`() {
    val value = ValueText.unquote("\"abc...+5496 more\"", true)!!
    assertEquals("abc", value.text)
    assertEquals(5496, value.omitted)
  }

  @Test
  fun `bytes that are no text are numbers`() {
    assertEquals("{\"a\": \"çay\"}", ValueText.show("{\"a\": \"çay\"}".toByteArray()))
    assertEquals("00000000  41 00 ff                                         A..", ValueText.show(byteArrayOf(0x41, 0, -1)))
  }

  @Test
  fun `the reason of a failed expression`() {
    val body = JsonParser.parseString("""{"error":{"id":2009,"format":"Unable to evaluate expression: {why}","variables":{"why":"b has no member Wrong"}}}""")
    assertEquals("Unable to evaluate expression: b has no member Wrong", ExpressionClient.reason(body))
    assertNull(ExpressionClient.reason(null))
    assertNull(ExpressionClient.reason(JsonParser.parseString("""{"error":{}}""")))
  }
}
