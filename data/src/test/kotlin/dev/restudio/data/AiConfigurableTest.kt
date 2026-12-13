package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.UIUtil
import dev.restudio.data.ai.AiConfigurable
import dev.restudio.data.ai.AiProvider
import javax.swing.JComboBox

class AiConfigurableTest : BasePlatformTestCase() {
  /** The Settings window gives approximately 650 pixels to a page at its default size. */
  fun `test the page fits in the Settings window`() {
    val page = AiConfigurable().createComponent()
    val providers = UIUtil.findComponentOfType(page, JComboBox::class.java)!!
    for (provider in AiProvider.entries) {
      providers.selectedItem = provider
      val width = page.minimumSize.width
      assertTrue("$provider: $width", width <= JBUIScale.scale(650))
    }
  }
}
