package dev.restudio.data

import com.intellij.openapi.Disposable
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import dev.restudio.data.api.DataNode
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataPasswords
import dev.restudio.data.model.DataSessions
import dev.restudio.data.ui.SourceEditor
import dev.restudio.data.ui.SourceEditorProvider
import dev.restudio.data.ui.SourceFile
import dev.restudio.data.ui.SourceTab
import dev.restudio.data.ui.openSourceNode
import junit.framework.TestCase.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Opens the editors of [tabs] for the connection [config] and waits until each one shows its rows. Each pair is the
 * tab and its node. A double-click on each node with a tab of its own opens that tab.
 */
fun checkSourceEditorUi(project: Project, parent: Disposable, config: ConnectionConfig, password: String?, tabs: List<Pair<SourceTab, DataNode?>>) {
  DataConnections.getInstance().save(config)
  DataPasswords.set(config.id, password)
  try {
    for ((tab, node) in tabs) {
      val file = SourceFile(tab, config.id, config.name, node, node?.name ?: tab.name)
      val editor = SourceEditorProvider().createEditor(project, file) as SourceEditor
      Disposer.register(parent, editor)
      waitFor({ "$tab: ${editor.loadedRows} rows" }) { editor.loadedRows > 0 }
      if (node != null && tab != SourceTab.KAFKA_GROUP) {
        assertTrue(openSourceNode(project, config, node))
        waitFor({ "$tab is not open" }) { FileEditorManager.getInstance(project).openFiles.any { it == file } }
      }
    }
  }
  finally {
    FileEditorManager.getInstance(project).openFiles.forEach { FileEditorManager.getInstance(project).closeFile(it) }
    runBlocking { DataSessions.getInstance(project).disconnect(config.id) }
    DataPasswords.set(config.id, null)
    DataConnections.getInstance().remove(config.id)
  }
}

private fun waitFor(state: () -> Any?, condition: () -> Boolean) {
  val end = System.currentTimeMillis() + 30_000
  while (!condition()) {
    check(System.currentTimeMillis() < end) { "The condition did not become true in 30 seconds: ${state()}" }
    PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
    Thread.sleep(20)
  }
}
