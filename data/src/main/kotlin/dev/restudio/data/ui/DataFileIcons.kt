package dev.restudio.data.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.FileIconProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import dev.restudio.data.admin.DatabaseServerFile
import dev.restudio.data.schema.ErDiagramFile
import javax.swing.Icon

/** The icons of the editor tabs of the data plugin. Their files are plain texts for the platform. */
class DataFileIcons : FileIconProvider, DumbAware {
  override fun getIcon(file: VirtualFile, flags: Int, project: Project?): Icon? = when (file) {
    is TableDataFile -> AllIcons.Nodes.DataTables
    is SourceFile -> when (file.tab) {
      SourceTab.MONGO_SERVER -> AllIcons.Nodes.DataSchema
      else -> AllIcons.Nodes.DataTables
    }
    is RedisServerFile, is DatabaseServerFile -> AllIcons.Nodes.DataSchema
    is ErDiagramFile -> AllIcons.FileTypes.Diagram
    else -> null
  }
}
