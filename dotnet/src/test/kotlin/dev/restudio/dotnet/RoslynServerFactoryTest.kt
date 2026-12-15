package dev.restudio.dotnet

import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.core.lsp.TracingClientFeatures
import dev.restudio.dotnet.lsp.RoslynServerFactory

class RoslynServerFactoryTest : BasePlatformTestCase() {
  /** The first call loads the settings. Run this test alone to check that. */
  fun `test a cancelled highlighting does not stop the client features`() {
    val indicator = EmptyProgressIndicator()
    ProgressManager.getInstance().runProcess({
      indicator.cancel()
      assertInstanceOf(RoslynServerFactory().createClientFeatures(), TracingClientFeatures::class.java)
    }, indicator)
  }
}
