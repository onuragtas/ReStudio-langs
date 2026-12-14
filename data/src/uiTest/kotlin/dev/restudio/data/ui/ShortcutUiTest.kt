package dev.restudio.data.ui

import com.intellij.driver.client.Remote
import com.intellij.driver.client.utility
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import java.awt.event.KeyEvent
import kotlin.time.Duration.Companion.seconds

/** The keys of the table data editor. The keys go to the IDE only while its window has the focus. */
class ShortcutUiTest {
  @Test
  fun keysOfTableEditor() {
    assumeFalse(screenIsLocked(), "The screen is locked, so no window can have the focus")
    val project = UiTestIde.newProject("shortcuts")
    val db = ShopDatabase(project)
    val shop = SeedConnection("ui-keys", "shop", "SQLITE", file = db.file.toString())
    UiTestIde.run("keysOfTableEditor", project, listOf(shop)) {
      val tree = openDatabases()
      tree.open("shop", "tables", "orders")
      tree.doubleClickPath("shop", "tables", "orders", fullMatch = false)
      val table = ui.editorTable()
      waitRows(table, 3)
      val command = if ("mac" in System.getProperty("os.name").lowercase()) KeyEvent.VK_META else KeyEvent.VK_CONTROL
      val mac = command == KeyEvent.VK_META
      // Only macOS has this function. On Linux the click below gives the focus.
      if (mac) withContext(OnDispatcher.EDT) { utility(RemoteDesktop::class).getDesktop().requestForeground(true) }
      Thread.sleep(2000)
      table.clickCell(0, 1)
      // The default keys are the thing that this test checks.
      @Suppress("OPT_IN_USAGE")
      fun keys(vararg codes: Int) {
        ui.keyboard { hotKey(*codes) }
        Thread.sleep(800)
      }
      // Add and submit.
      if (mac) keys(command, KeyEvent.VK_N) else keys(KeyEvent.VK_ALT, KeyEvent.VK_INSERT)
      waitRows(table, 4)
      keys(command, KeyEvent.VK_S)
      waitFor("The new row is in the file", 20.seconds) { db.count() == 4 }
      Thread.sleep(1500)
      // Another program adds a row. Refresh shows it.
      db.execute("INSERT INTO orders DEFAULT VALUES")
      if (mac) keys(command, KeyEvent.VK_R) else keys(command, KeyEvent.VK_F5)
      waitRows(table, 5)
      // Delete and revert, then delete and submit with Enter.
      table.clickCell(4, 1)
      if (mac) keys(command, KeyEvent.VK_BACK_SPACE) else keys(command, KeyEvent.VK_Y)
      keys(command, KeyEvent.VK_ALT, KeyEvent.VK_Z)
      keys(command, KeyEvent.VK_ENTER)
      assertEquals(5, db.count())
      table.clickCell(4, 1)
      if (mac) keys(command, KeyEvent.VK_BACK_SPACE) else keys(command, KeyEvent.VK_Y)
      keys(command, KeyEvent.VK_ENTER)
      waitFor("The row is not in the file", 20.seconds) { db.count() == 4 }
      Thread.sleep(1500)
      // The filter keys go to the WHERE box.
      table.clickCell(0, 1)
      keys(command, KeyEvent.VK_F)
      waitFor("The WHERE box has the focus", 10.seconds) { ui.whereField().isFocusOwner() }
      // In a text field, the delete keys change the text and not the rows.
      if (mac) keys(command, KeyEvent.VK_BACK_SPACE)
      keys(command, KeyEvent.VK_ENTER)
      assertEquals(4, db.count())
    }
  }

  private fun screenIsLocked(): Boolean {
    if ("mac" !in System.getProperty("os.name").lowercase()) return false
    val process = ProcessBuilder("/usr/sbin/ioreg", "-n", "Root", "-d1").start()
    return process.inputStream.bufferedReader().readText().contains("\"CGSSessionScreenIsLocked\"=Yes")
  }
}

@Remote("java.awt.Desktop")
interface RemoteDesktop {
  fun getDesktop(): RemoteDesktop
  fun requestForeground(allWindows: Boolean)
}
