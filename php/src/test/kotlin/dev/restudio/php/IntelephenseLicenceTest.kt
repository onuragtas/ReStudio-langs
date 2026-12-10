package dev.restudio.php

import com.google.gson.JsonObject
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.php.settings.IntelephenseLicence

class IntelephenseLicenceTest : BasePlatformTestCase() {
  fun `test the key goes into the licenceKey option`() {
    assertEquals(mapOf("licenceKey" to "ABC123"), IntelephenseLicence.initializationOptions(null, " ABC123 "))
    assertEquals(
      mapOf("storagePath" to "/tmp/i", "licenceKey" to "ABC123"),
      IntelephenseLicence.initializationOptions(mapOf("storagePath" to "/tmp/i"), "ABC123"),
    )
    val json = JsonObject().apply { addProperty("storagePath", "/tmp/i") }
    val result = IntelephenseLicence.initializationOptions(json, "ABC123") as JsonObject
    assertEquals("ABC123", result["licenceKey"].asString)
    assertEquals("/tmp/i", result["storagePath"].asString)
    assertNull("The input stays as it is", json["licenceKey"])
  }

  fun `test no key keeps the options`() {
    assertNull(IntelephenseLicence.initializationOptions(null, null))
    val options = mapOf("storagePath" to "/tmp/i")
    assertSame(options, IntelephenseLicence.initializationOptions(options, "  "))
  }

  fun `test the key is in the password store`() {
    try {
      IntelephenseLicence.set("KEY-1")
      assertEquals("KEY-1", IntelephenseLicence.get())
      IntelephenseLicence.set("")
      assertNull(IntelephenseLicence.get())
    }
    finally {
      IntelephenseLicence.set(null)
    }
  }

  fun `test the key is not in the settings file`() {
    val fields = dev.restudio.php.settings.PhpSettings.Options::class.java.declaredFields.map { it.name.lowercase() }
    assertTrue(fields.toString(), fields.none { "licen" in it })
  }
}
