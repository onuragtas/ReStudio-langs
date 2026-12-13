package dev.restudio.data

import com.google.gson.JsonParser
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.value.ValueFormat
import dev.restudio.data.value.ValueFormats
import java.io.ByteArrayOutputStream
import java.io.ObjectOutputStream
import java.io.Serializable
import java.util.Base64

class ValueFormatsTest : BasePlatformTestCase() {
  private fun json(bytes: ByteArray, format: ValueFormat) = JsonParser.parseString(ValueFormats.show(bytes, format)).asJsonObject

  fun `test text json hex and base64 go both ways`() {
    val text = "Ğüş 漢字 😀"
    assertEquals(text, ValueFormats.show(ValueFormats.parse(text, ValueFormat.TEXT), ValueFormat.TEXT))
    assertEquals("{\n  \"a\": [\n    1,\n    null\n  ]\n}", ValueFormats.show("""{"a":[1,null]}""".toByteArray(), ValueFormat.JSON))
    assertTrue(runCatching { ValueFormats.parse("{a:", ValueFormat.JSON) }.isFailure)
    val binary = byteArrayOf(0, 1, -1, 16)
    val dump = ValueFormats.show(binary, ValueFormat.HEX)
    assertEquals("00000000  00 01 ff 10" + " ".repeat(39) + "|....|", dump)
    // A dump goes back to the same bytes; the offset and the ASCII text do not count.
    assertEquals(binary.toList(), ValueFormats.parse(dump, ValueFormat.HEX).toList())
    assertEquals(binary.toList(), ValueFormats.parse("00 01 FF\n10", ValueFormat.HEX).toList())
    assertTrue(runCatching { ValueFormats.parse("0g", ValueFormat.HEX) }.isFailure)
    assertEquals(text, ValueFormats.show(ValueFormats.parse(text, ValueFormat.BASE64), ValueFormat.BASE64))
    assertTrue(runCatching { ValueFormats.parse("x", ValueFormat.JAVA) }.isFailure)
  }

  fun `test detects the format`() {
    assertEquals(ValueFormat.JSON, ValueFormats.detect("""[{"a": 1}]""".toByteArray()))
    assertEquals(ValueFormat.TEXT, ValueFormats.detect("merhaba {".toByteArray()))
    assertEquals(ValueFormat.HEX, ValueFormats.detect(byteArrayOf(0xC3.toByte(), 0x28)))
    assertEquals(ValueFormat.JAVA, ValueFormats.detect(javaBytes(arrayListOf("a"))))
    assertEquals(ValueFormat.PHP, ValueFormats.detect("""a:1:{s:1:"k";i:1;}""".toByteArray()))
    assertEquals(ValueFormat.PICKLE, ValueFormats.detect(Base64.getDecoder().decode(PICKLE_4)))
    assertEquals(ValueFormat.MSGPACK, ValueFormats.detect(byteArrayOf(0x82.toByte(), 0xA1.toByte(), 0x61, 0x01, 0xA1.toByte(), 0x62, 0xC3.toByte())))
    // Random binary data is not a list of MessagePack numbers.
    assertEquals(ValueFormat.HEX, ValueFormats.detect(byteArrayOf(0, 1, -1, 0x62, 0x69)))
    assertTrue(runCatching { ValueFormats.show(byteArrayOf(0, 1, -1), ValueFormat.MSGPACK) }.isFailure)
  }

  fun `test reads MessagePack`() {
    // {"compact": true, "schema": 0, "list": [1, -1, 300, "ü"], "f": 1.5, "n": nil}
    val bytes = byteArrayOf(
      0x85.toByte(), 0xA7.toByte(), *"compact".toByteArray(), 0xC3.toByte(), 0xA6.toByte(), *"schema".toByteArray(), 0x00,
      0xA4.toByte(), *"list".toByteArray(), 0x94.toByte(), 0x01, 0xFF.toByte(), 0xCD.toByte(), 0x01, 0x2C,
      0xA2.toByte(), *"ü".toByteArray(), 0xA1.toByte(), *"f".toByteArray(), 0xCB.toByte(), 0x3F, 0xF8.toByte(), 0, 0, 0, 0, 0, 0,
      0xA1.toByte(), *"n".toByteArray(), 0xC0.toByte(),
    )
    val o = json(bytes, ValueFormat.MSGPACK)
    assertTrue(o["compact"].asBoolean)
    assertEquals(listOf(1, -1, 300), o["list"].asJsonArray.take(3).map { it.asInt })
    assertEquals("ü", o["list"].asJsonArray[3].asString)
    assertEquals(1.5, o["f"].asDouble)
    assertTrue(o["n"].isJsonNull)
    assertTrue(runCatching { ValueFormats.show(byteArrayOf(0x92.toByte(), 1), ValueFormat.MSGPACK) }.isFailure)
  }

  fun `test reads PHP serialize`() {
    val php = """O:4:"User":3:{s:4:"name";s:5:"Ayşe";s:7:"${'\u0000'}*${'\u0000'}tags";a:2:{i:0;s:2:"go";i:1;d:1.5;}s:6:"active";b:1;}"""
    val o = json(php.toByteArray(), ValueFormat.PHP)
    assertEquals("User", o["__class"].asString)
    assertEquals("Ayşe", o["name"].asString)
    assertEquals("go", o["tags"].asJsonObject["0"].asString)
    assertTrue(o["active"].asBoolean)
    assertTrue(runCatching { ValueFormats.show("""s:9:"short";""".toByteArray(), ValueFormat.PHP) }.isFailure)
  }

  fun `test reads Python pickle of each protocol`() {
    for (data in listOf(PICKLE_0, PICKLE_2, PICKLE_4)) {
      val o = json(Base64.getDecoder().decode(data), ValueFormat.PICKLE)
      assertEquals("Ada", o["name"].asString)
      assertEquals(listOf("go", "php"), o["tags"].asJsonArray.map { it.asString })
      assertEquals(42, o["n"].asInt)
      assertEquals("1180591620717411303424", o["big"].asString)
      assertEquals(1.5, o["f"].asDouble)
      assertTrue(o["none"].isJsonNull)
      assertTrue(o["ok"].asBoolean)
      assertEquals(listOf(1, 2), o["t"].asJsonArray.map { it.asInt })
    }
  }

  data class Address(val city: String) : Serializable
  data class Customer(val name: String, val age: Int, val score: Double, val address: Address, val tags: List<String>) : Serializable

  fun `test reads Java serialization`() {
    val customer = Customer("Ada", 36, 9.5, Address("İzmir"), arrayListOf("go", "php"))
    val o = json(javaBytes(customer), ValueFormat.JAVA)
    assertEquals(Customer::class.java.name, o["__class"].asString)
    assertEquals("Ada", o["name"].asString)
    assertEquals(36, o["age"].asInt)
    assertEquals("İzmir", o["address"].asJsonObject["city"].asString)
    // The common JDK classes show as plain JSON.
    assertEquals(listOf("go", "php"), o["tags"].asJsonArray.map { it.asString })
    val map = json(javaBytes(linkedMapOf("k" to 1L, "big" to java.math.BigDecimal("12.50"), "id" to java.util.UUID(1, 2), "at" to java.util.Date(0))), ValueFormat.JAVA)
    assertEquals(1L, map["k"].asLong)
    assertEquals("12.50", map["big"].asString)
    assertEquals("00000000-0000-0001-0000-000000000002", map["id"].asString)
    assertEquals("1970-01-01T00:00:00Z", map["at"].asString)
  }

  private fun javaBytes(value: Any): ByteArray =
    ByteArrayOutputStream().also { out -> ObjectOutputStream(out).use { it.writeObject(value) } }.toByteArray()

  private companion object {
    const val PICKLE_0 = "KGRwMApWbmFtZQpwMQpWQWRhCnAyCnNWdGFncwpwMwoobHA0ClZnbwpwNQphVnBocApwNgphc1ZuCnA3Ckk0MgpzVmJpZwpwOApMMTE4MDU5MTYyMDcxNzQxMTMwMzQyNEwKc1ZmCnA5CkYxLjUKc1Zub25lCnAxMApOc1ZvawpwMTEKSTAxCnNWdApwMTIKKEkxCkkyCnRwMTMKc1ZiCnAxNApjX2NvZGVjcwplbmNvZGUKcDE1CihWXHUwMDAwAQpwMTYKVmxhdGluMQpwMTcKdHAxOApScDE5CnNWcwpwMjAKY19fYnVpbHRpbl9fCnNldApwMjEKKChscDIyCkkzCmF0cDIzClJwMjQKcy4="
    const val PICKLE_2 = "gAJ9cQAoWAQAAABuYW1lcQFYAwAAAEFkYXECWAQAAAB0YWdzcQNdcQQoWAIAAABnb3EFWAMAAABwaHBxBmVYAQAAAG5xB0sqWAMAAABiaWdxCIoJAAAAAAAAAABAWAEAAABmcQlHP/gAAAAAAABYBAAAAG5vbmVxCk5YAgAAAG9rcQuIWAEAAAB0cQxLAUsChnENWAEAAABicQ5jX2NvZGVjcwplbmNvZGUKcQ9YAgAAAAABcRBYBgAAAGxhdGluMXERhnESUnETWAEAAABzcRRjX19idWlsdGluX18Kc2V0CnEVXXEWSwNhhXEXUnEYdS4="
    const val PICKLE_4 = "gASVdwAAAAAAAAB9lCiMBG5hbWWUjANBZGGUjAR0YWdzlF2UKIwCZ2+UjANwaHCUZYwBbpRLKowDYmlnlIoJAAAAAAAAAABAjAFmlEc/+AAAAAAAAIwEbm9uZZROjAJva5SIjAF0lEsBSwKGlIwBYpRDAgABlIwBc5SPlChLA5B1Lg=="
  }
}
