package dev.restudio.go

import com.intellij.openapi.fileEditor.impl.NonProjectFileWritingAccessExtension
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.go.ide.GoLibraryWritingAccess

/** gopls goes into `vendor/` for a library symbol when the module has `vendor/modules.txt` (probe case `gopls-vendor`). */
class GoLibraryWritingAccessTest : BasePlatformTestCase() {
  fun `test vendor files of go mod vendor are protected`() {
    myFixture.addFileToProject("vendor/modules.txt", "# github.com/google/uuid v1.6.0\n")
    val library = myFixture.addFileToProject("vendor/github.com/google/uuid/version4.go", "package uuid\n").virtualFile
    val own = myFixture.addFileToProject("main.go", "package main\n").virtualFile
    val access = GoLibraryWritingAccess()
    assertTrue(access.isNotWritable(library))
    assertFalse(access.isNotWritable(own))
  }

  fun `test a vendor directory without modules txt is not protected`() {
    val file = myFixture.addFileToProject("other/vendor/a.go", "package a\n").virtualFile
    assertFalse(GoLibraryWritingAccess().isNotWritable(file))
  }

  fun `test the rule is registered`() {
    val rules = NonProjectFileWritingAccessExtension.EP_NAME.getExtensions(project)
    assertTrue(rules.any { it is GoLibraryWritingAccess })
  }
}
