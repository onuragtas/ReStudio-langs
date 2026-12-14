package dev.restudio.php

import com.google.gson.JsonParser
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.php.stubs.PhpExtraStubs
import java.nio.file.Files

class PhpExtraStubsTest : BasePlatformTestCase() {
  private fun lock(version: String) = """{"packages":[{"name":"a/b","version":"3.0"},{"name":"mongodb/mongodb","version":"$version"}]}"""

  fun `test only a project with version 2 of the extension gets no stubs`() {
    fun require(name: String, version: String) = """{"require":{"$name":"$version"}}"""
    assertFalse(PhpExtraStubs.usesMongoDb2(null, null))
    assertFalse(PhpExtraStubs.usesMongoDb2("not json", "[]"))
    assertFalse(PhpExtraStubs.usesMongoDb2(require("ext-mongodb", "*"), null))
    assertFalse(PhpExtraStubs.usesMongoDb2(require("ext-mongodb", "^1.20"), null))
    assertFalse(PhpExtraStubs.usesMongoDb2(require("ext-mongodb", "^1.20 || ^2.0"), null))
    assertTrue(PhpExtraStubs.usesMongoDb2(require("ext-mongodb", "^2.0"), null))
    assertTrue(PhpExtraStubs.usesMongoDb2(require("mongodb/mongodb", ">=2.1"), null))
    // The lock file has the real version.
    assertFalse(PhpExtraStubs.usesMongoDb2(require("mongodb/mongodb", "^2.0"), lock("1.19.1")))
    assertTrue(PhpExtraStubs.usesMongoDb2(require("mongodb/mongodb", "*"), lock("v2.1.0")))
  }

  fun `test the folder has the stub file`() {
    val root = Files.createTempDirectory("php-stubs")
    val text = Files.readString(PhpExtraStubs.directory(root)!!.resolve("mongodb-1.php"))
    for (name in listOf("fromJSON", "fromPHP", "toCanonicalExtendedJSON", "toRelaxedExtendedJSON", "toJSON", "toPHP")) {
      assertTrue(name, text.contains("function $name("))
    }
    Files.writeString(root.resolve("composer.lock"), lock("2.0.0"))
    assertNull(PhpExtraStubs.directory(root))
    assertFalse(PhpExtraStubs.hasOwnPhpactorStubs(root))
    Files.writeString(root.resolve(".phpactor.json"), """{"indexer.stub_paths": ["x"]}""")
    assertTrue(PhpExtraStubs.hasOwnPhpactorStubs(root))
  }

  fun `test the options of the user stay`() {
    fun json(text: String) = JsonParser.parseString(text)
    assertEquals(json("""{"indexer.stub_paths":["/s"]}"""), PhpExtraStubs.phpactorOptions(null, "/s"))
    assertEquals(json("""{"a":1,"indexer.stub_paths":["/u","/s"]}"""), PhpExtraStubs.phpactorOptions(json("""{"a":1,"indexer.stub_paths":["/u"]}"""), "/s"))
    assertEquals(json("""{"intelephense":{"environment":{"includePaths":["/s"]}}}"""), PhpExtraStubs.intelephenseSettings(null, "/s"))
    assertEquals(
      json("""{"intelephense":{"files":{"maxSize":5},"environment":{"phpVersion":"8.1","includePaths":["/u","/s"]}}}"""),
      PhpExtraStubs.intelephenseSettings(json("""{"intelephense":{"files":{"maxSize":5},"environment":{"phpVersion":"8.1","includePaths":["/u"]}}}"""), "/s"),
    )
  }
}
