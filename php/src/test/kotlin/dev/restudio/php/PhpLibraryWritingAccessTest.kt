package dev.restudio.php

import com.intellij.openapi.fileEditor.impl.NonProjectFileWritingAccessExtension
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.php.ide.PhpLibraryWritingAccess

/** Phpactor goes into `vendor/` for a library symbol, for example `Route::get` (probe case `phpactor-library`). */
class PhpLibraryWritingAccessTest : BasePlatformTestCase() {
  fun `test Composer vendor files are protected`() {
    myFixture.addFileToProject("composer.json", "{}")
    val library = myFixture.addFileToProject("vendor/laravel/framework/src/Illuminate/Support/Facades/Route.php", "<?php\n").virtualFile
    val own = myFixture.addFileToProject("routes/web.php", "<?php\n").virtualFile
    val access = PhpLibraryWritingAccess()
    assertTrue(access.isNotWritable(library))
    assertFalse(access.isNotWritable(own))
  }

  fun `test a vendor directory without composer json is not protected`() {
    val file = myFixture.addFileToProject("app/vendor/Thing.php", "<?php\n").virtualFile
    assertFalse(PhpLibraryWritingAccess().isNotWritable(file))
  }

  fun `test the rule is registered`() {
    assertTrue(NonProjectFileWritingAccessExtension.EP_NAME.getExtensions(project).any { it is PhpLibraryWritingAccess })
  }
}
