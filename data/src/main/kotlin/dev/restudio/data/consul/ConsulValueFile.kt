package dev.restudio.data.consul

import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.testFramework.LightVirtualFile
import dev.restudio.data.DataBundle
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataSessions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The value of a Consul key in an editor. The name of the key gives the file type. The editor is read-only. */
class ConsulValueFile(val connectionId: String, val key: String, text: String) : LightVirtualFile(key.substringAfterLast('/'), text) {
  init {
    isWritable = false
  }
}

/** Reads the value of [key] again and opens it. */
fun openConsulValue(project: Project, config: ConnectionConfig, key: String) {
  val sessions = DataSessions.getInstance(project)
  sessions.scope.launch {
    val value = runCatching { sessions.use(config.id) { it.consul()!!.value(key) } }
    withContext(Dispatchers.EDT) {
      value.onSuccess { bytes ->
        val manager = FileEditorManager.getInstance(project)
        manager.openFiles.filterIsInstance<ConsulValueFile>().filter { it.connectionId == config.id && it.key == key }.forEach(manager::closeFile)
        OpenFileDescriptor(project, ConsulValueFile(config.id, key, EnvironmentFile.text(bytes))).navigate(true)
      }
      value.onFailure { Messages.showErrorDialog(project, it.message ?: it.javaClass.simpleName, DataBundle.message("source.error.title")) }
    }
  }
}
