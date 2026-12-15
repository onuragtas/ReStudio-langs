package dev.restudio.php

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.fixtures.TempDirTestFixture
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import com.intellij.util.concurrency.AppExecutorUtil
import dev.restudio.php.analysis.PhpStan
import dev.restudio.php.analysis.PhpStanProblem
import kotlinx.coroutines.runBlocking

class PhpStanHighlightingTest : BasePlatformTestCase() {
  override fun createTempDirTestFixture(): TempDirTestFixture = TempDirTestFixtureImpl()

  fun `test the editor shows a PHPStan problem`() {
    val file = myFixture.tempDirFixture.createFile("Price.php", "<?php\nfunction name(): string\n{\n    return 42;\n}\n")
    myFixture.openFileInEditor(file)
    myFixture.doHighlighting()
    val problem = PhpStanProblem(4, "should return string but returns int.", "return.type", null)
    val shown = AppExecutorUtil.getAppExecutorService().submit {
      runBlocking { PhpStan.getInstance(project).show(listOf(file.path), mapOf(file.path to listOf(problem))) }
    }
    PlatformTestUtil.waitWithEventsDispatching("The problem is in the editor", { shown.isDone }, 10)
    shown.get()
    val found = myFixture.doHighlighting().mapNotNull { it.description }
    assertTrue(found.toString(), found.any { "should return string" in it })
  }
}
