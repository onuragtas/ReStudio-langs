package dev.restudio.data

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.wm.ToolWindowAnchor
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.ui.DatabasesPlacement

/** The "Databases" tool window moves to the right once. A later move of the user stays. */
class DatabasesPlacementTest : BasePlatformTestCase() {
  fun `test the window moves to the right once`() {
    val properties = PropertiesComponent.getInstance(project)
    properties.unsetValue(DatabasesPlacement.KEY)
    try {
      var moves = 0
      // The window is not registered yet: nothing happens, and the next start tries again.
      assertFalse(DatabasesPlacement.move(properties, null) { moves++ })
      assertFalse(properties.getBoolean(DatabasesPlacement.KEY))
      assertTrue(DatabasesPlacement.move(properties, ToolWindowAnchor.LEFT) { moves++ })
      assertEquals(1, moves)
      // The user puts it back on the left. The next start does not move it again.
      assertFalse(DatabasesPlacement.move(properties, ToolWindowAnchor.LEFT) { moves++ })
      assertEquals(1, moves)
      // A window that the user already put elsewhere does not move.
      properties.unsetValue(DatabasesPlacement.KEY)
      assertFalse(DatabasesPlacement.move(properties, ToolWindowAnchor.BOTTOM) { moves++ })
      assertEquals(1, moves)
      assertTrue(properties.getBoolean(DatabasesPlacement.KEY))
    }
    finally {
      properties.unsetValue(DatabasesPlacement.KEY)
    }
  }
}
