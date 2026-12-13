package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.ui.WrapRow
import java.awt.Dimension
import javax.swing.JPanel

/** The row that wraps in a narrow editor. */
class WrapRowTest : BasePlatformTestCase() {
  private val first by lazy { JPanel().apply { preferredSize = Dimension(300, 30) } }
  private val second by lazy { JPanel().apply { preferredSize = Dimension(200, 24) } }
  private val row by lazy { WrapRow(first, second) }

  private fun layout(width: Int) {
    row.setSize(width, 60)
    row.setSize(width, row.preferredSize.height)
    row.doLayout()
  }

  fun `test a wide row shows both parts side by side`() {
    layout(600)
    assertEquals(30, row.height)
    assertEquals(0, first.x)
    assertEquals(400, second.x)
    assertEquals(200, second.width)
    assertEquals(first.y, second.y)
  }

  fun `test a narrow row puts the second part below`() {
    layout(250)
    assertEquals(54, row.height)
    assertEquals(250, first.width)
    assertEquals(30, second.y)
    assertEquals(0, second.x)
    assertEquals(250, second.width)
  }
}
