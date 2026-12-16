package dev.restudio.php

import dev.restudio.php.include.PhpIncludePaths
import dev.restudio.php.include.PhpPathPattern
import dev.restudio.php.include.PhpSourceFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhpPathAtTest {
  /** The `|` in [code] is the place of the click. `?` in the result is a part that the source does not show. */
  private fun at(code: String): List<String>? {
    val source = "<?php\n$code"
    return PhpIncludePaths().at(PhpSourceFile("/shop/app/index.php", source.replace("|", "")), source.indexOf('|'))
      ?.second?.map { it.text.replace(PhpPathPattern.ANY, '?') }
  }

  @Test
  fun `finds the path of an include`() {
    assertEquals(listOf("/shop/app/config.catalog.php"), at("include __DIR__ . '/config.ca|talog.php';"))
    assertEquals(listOf("/shop/config.php"), at("require_once(dirname(__DIR__) . \"/con|fig.php\");"))
    assertEquals(listOf("/shop/config.php"), at("\$x = require __DIR__ . '/../con|fig.php';"))
    assertEquals(listOf("lib/a.php"), at("include 'lib/|a.php';"))
  }

  @Test
  fun `finds a path outside an include`() {
    assertEquals(listOf("/shop/app/data/a.json"), at("\$x = file_get_contents(__DIR__ . '/data/|a.json');"))
    assertEquals(listOf("/shop/data/a.json"), at("f(1, dirname(__DIR__) . '/data/|a.json', 2);"))
    assertEquals(listOf("/shop/app/a/b.json"), at("define('ROOT', __DIR__); f(ROOT . '/|a' . '/b.json');"))
    assertEquals(listOf("/shop/app/v/a.php"), at("function f() { \$dir = __DIR__ . '/v'; return \$dir . '/a|.php'; }"))
  }

  @Test
  fun `keeps the unknown part`() {
    assertEquals(listOf("?/a.json"), at("f(\$root . '/a|.json');"))
  }

  @Test
  fun `ignores the other texts`() {
    assertNull(at("echo 'hel|lo';"))
    assertNull(at("ec|ho 'a/b.php';"))
    assertNull(at("f(''|);"))
  }

  @Test
  fun `accepts incomplete code`() {
    at("include __DIR__ . '/a|.php")
    at("f((('a/|b.php' . ")
    at(") . 'a/|b.php' . (")
  }
}
