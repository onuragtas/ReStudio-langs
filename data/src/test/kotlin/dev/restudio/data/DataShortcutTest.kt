package dev.restudio.data

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.keymap.KeymapUtil
import com.intellij.openapi.keymap.ex.KeymapManagerEx
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.ui.DataShortcut
import dev.restudio.data.ui.withShortcut
import javax.swing.JPanel
import javax.swing.KeyStroke

/** The keys of the data editors: their defaults, and a change by the user. */
class DataShortcutTest : BasePlatformTestCase() {
  private fun keys(keymap: String, shortcut: DataShortcut): List<String> =
    KeymapManagerEx.getInstanceEx().getKeymap(keymap)!!.getShortcuts(shortcut.actionId).map { (it as KeyboardShortcut).firstKeyStroke.toString() }

  fun `test default keys`() {
    for ((keymap, main) in mapOf("\$default" to "ctrl", "Mac OS X 10.5+" to "meta", "Mac OS X" to "meta")) {
      assertEquals(keymap, listOf("$main pressed S", "$main pressed ENTER"), keys(keymap, DataShortcut.SUBMIT))
      assertEquals(keymap, listOf("$main pressed F"), keys(keymap, DataShortcut.FILTER))
      assertEquals(keymap, listOf(if (main == "meta") "meta pressed R" else "ctrl pressed F5"), keys(keymap, DataShortcut.REFRESH))
      assertEquals(keymap, listOf(if (main == "meta") "meta pressed BACK_SPACE" else "ctrl pressed Y"), keys(keymap, DataShortcut.DELETE))
      assertEquals(keymap, listOf(if (main == "meta") "meta pressed N" else "alt pressed INSERT"), keys(keymap, DataShortcut.ADD))
    }
    for (shortcut in DataShortcut.entries) {
      val action = ActionManager.getInstance().getAction(shortcut.actionId)
      assertFalse(shortcut.actionId, action.templatePresentation.text.isNullOrEmpty())
      assertEquals(shortcut.actionId, 3, listOf("\$default", "Mac OS X 10.5+", "Mac OS X").count { keys(it, shortcut).isNotEmpty() })
    }
  }

  fun `test a change of the keymap applies to an open editor`() {
    val panel = JPanel()
    val action: AnAction = object : DumbAwareAction() {
      override fun actionPerformed(e: AnActionEvent) = Unit
    }.withShortcut(DataShortcut.REFRESH, panel)
    assertTrue(action in ActionUtil.getActions(panel))
    val keymap = KeymapManager.getInstance().activeKeymap
    val key = KeyboardShortcut(KeyStroke.getKeyStroke("F8"), null)
    keymap.addShortcut(DataShortcut.REFRESH.actionId, key)
    try {
      assertTrue(KeymapUtil.getShortcutsText(action.shortcutSet.shortcuts), key in action.shortcutSet.shortcuts)
    }
    finally {
      keymap.removeShortcut(DataShortcut.REFRESH.actionId, key)
    }
  }
}
