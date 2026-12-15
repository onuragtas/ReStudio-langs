package dev.restudio.php

import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.fixtures.TempDirTestFixture
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import com.intellij.util.concurrency.AppExecutorUtil
import dev.restudio.php.analysis.PhpStan
import dev.restudio.php.analysis.PhpStanAnnotator
import dev.restudio.php.analysis.PhpStanProblem
import kotlinx.coroutines.runBlocking

/** The tests open no editor, because an open PHP file starts the language server. */
class PhpStanHighlightingTest : BasePlatformTestCase() {
  override fun createTempDirTestFixture(): TempDirTestFixture = TempDirTestFixtureImpl()

  fun `test the annotator gets the problems of a run`() {
    val file = myFixture.tempDirFixture.createFile("Price.php", "<?php\nfunction name(): string\n{\n    return 42;\n}\n")
    val psiFile = PsiManager.getInstance(project).findFile(file)!!
    val problem = PhpStanProblem(4, "should return string but returns int.", "return.type", null)
    show(psiFile, listOf(problem))
    assertEquals(listOf(problem), PhpStanAnnotator().collectInformation(psiFile))
    show(psiFile, emptyList())
    assertNull(PhpStanAnnotator().collectInformation(psiFile))
  }

  /** PHPStan runs in the background. [PhpStan.show] also updates the editors there. */
  private fun show(file: PsiFile, problems: List<PhpStanProblem>) {
    val path = file.virtualFile.path
    val shown = AppExecutorUtil.getAppExecutorService().submit {
      runBlocking { PhpStan.getInstance(project).show(listOf(path), mapOf(path to problems)) }
    }
    PlatformTestUtil.waitWithEventsDispatching("PHPStan shows the problems", { shown.isDone }, 10)
    shown.get()
  }
}
