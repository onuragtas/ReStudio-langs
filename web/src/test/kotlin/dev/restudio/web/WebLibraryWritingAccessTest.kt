package dev.restudio.web

import com.intellij.openapi.fileEditor.impl.NonProjectFileWritingAccessExtension
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.web.ide.WebLibraryWritingAccess

/** vtsls goes into `node_modules/@types/react/index.d.ts` for `useState` (probe case `vtsls-library`). */
class WebLibraryWritingAccessTest : BasePlatformTestCase() {
  fun `test node_modules files are protected`() {
    val library = myFixture.addFileToProject("node_modules/@types/react/index.d.ts", "export {}\n").virtualFile
    val own = myFixture.addFileToProject("src/App.tsx", "export {}\n").virtualFile
    val access = WebLibraryWritingAccess()
    assertTrue(access.isNotWritable(library))
    assertFalse(access.isNotWritable(own))
  }

  fun `test the rule is registered`() {
    assertTrue(NonProjectFileWritingAccessExtension.EP_NAME.getExtensions(project).any { it is WebLibraryWritingAccess })
  }
}
