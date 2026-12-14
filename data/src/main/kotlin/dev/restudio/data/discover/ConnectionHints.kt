package dev.restudio.data.discover

import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.icons.AllIcons
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.ExternalAnnotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.EditorNotificationProvider
import com.intellij.ui.EditorNotifications
import dev.restudio.data.DataBundle
import java.util.function.Function
import javax.swing.Icon
import javax.swing.JComponent

/**
 * Shows a database icon beside each text that names a database which Databases does not have. It works in each language,
 * because it reads the text of the file.
 */
class ConnectionAnnotator : ExternalAnnotator<ConnectionAnnotator.Input, List<FoundConnection>>(), DumbAware {
  class Input(val project: Project, val file: VirtualFile, val text: String)

  // The file can have errors, for example while the user types.
  override fun collectInformation(file: PsiFile, editor: Editor, hasErrors: Boolean): Input? = collectInformation(file)

  override fun collectInformation(file: PsiFile): Input? {
    val viewProvider = file.viewProvider
    // A file with two languages, for example PHP with HTML, comes one time for each language.
    if (viewProvider.getPsi(viewProvider.baseLanguage) !== file) return null
    val virtual = viewProvider.virtualFile
    if (!ProjectConnections.getInstance(file.project).accepts(virtual)) return null
    return Input(file.project, virtual, viewProvider.document?.text ?: return null)
  }

  override fun doAnnotate(input: Input): List<FoundConnection> {
    val connections = ProjectConnections.getInstance(input.project)
    return ReadAction.nonBlocking<List<FoundConnection>> {
      if (input.file.isValid) connections.unsaved(connections.scan(input.file, input.text)) else emptyList()
    }.executeSynchronously()
  }

  override fun apply(file: PsiFile, found: List<FoundConnection>, holder: AnnotationHolder) {
    val virtual = file.viewProvider.virtualFile
    val before = virtual.getUserData(ProjectConnections.IN_FILE).orEmpty().map { it.key }
    virtual.putUserData(ProjectConnections.IN_FILE, found)
    if (before != found.map { it.key }) EditorNotifications.getInstance(file.project).updateNotifications(virtual)
    for (one in found) {
      val range = TextRange(one.start, one.end)
      if (range.isEmpty || range.endOffset > file.textLength) continue
      holder.newSilentAnnotation(HighlightSeverity.INFORMATION).range(range)
        .gutterIconRenderer(ConnectionGutterIcon(file.project, one)).withFix(AddConnectionIntention(one)).create()
    }
  }
}

private class ConnectionGutterIcon(private val project: Project, private val found: FoundConnection) : GutterIconRenderer(), DumbAware {
  override fun getIcon(): Icon = AllIcons.Nodes.DataTables
  override fun getTooltipText(): String = DataBundle.message("discover.gutter", found.config.kind.displayName, found.config.location())
  override fun getAccessibleName(): String = DataBundle.message("discover.intention")
  override fun isNavigateAction(): Boolean = true
  override fun getAlignment(): Alignment = Alignment.LEFT
  override fun getClickAction(): AnAction = object : DumbAwareAction(DataBundle.message("discover.intention")) {
    override fun actionPerformed(e: AnActionEvent) = ConnectionImport.addOne(project, found)
  }

  // Equal icons stay in the gutter between two runs, so they do not blink.
  override fun equals(other: Any?): Boolean = other is ConnectionGutterIcon && other.found.key == found.key && other.found.password == found.password
  override fun hashCode(): Int = found.key.hashCode()
}

private class AddConnectionIntention(private val found: FoundConnection) : IntentionAction, DumbAware {
  override fun getText(): String = DataBundle.message("discover.intention")
  override fun getFamilyName(): String = text
  override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?): Boolean = true
  override fun startInWriteAction(): Boolean = false
  override fun generatePreview(project: Project, editor: Editor, file: PsiFile): IntentionPreviewInfo = IntentionPreviewInfo.EMPTY
  override fun invoke(project: Project, editor: Editor?, file: PsiFile?) = ConnectionImport.addOne(project, found)
}

/** The bar above a file with new connections. "Hide" removes it for these connections; their gutter icons stay. */
class ConnectionBanner : EditorNotificationProvider, DumbAware {
  override fun collectNotificationData(project: Project, file: VirtualFile): Function<in FileEditor, out JComponent?>? {
    val inFile = file.getUserData(ProjectConnections.IN_FILE) ?: return null
    val connections = ProjectConnections.getInstance(project)
    if (connections.isExample(file)) return null
    val found = connections.unsaved(inFile).filter { !connections.isHidden(it) && it.note != FoundNote.NOT_PUBLISHED }
    if (found.isEmpty()) return null
    val place = file.name
    return Function { editor ->
      if (editor !is TextEditor) return@Function null
      EditorNotificationPanel(editor, EditorNotificationPanel.Status.Info).apply {
        text = if (found.size == 1) DataBundle.message("discover.banner.one", found[0].config.kind.displayName, found[0].config.location())
        else DataBundle.message("discover.banner.many", found.size)
        createActionLabel(DataBundle.message("discover.banner.add")) {
          if (found.size == 1) ConnectionImport.addOne(project, found[0])
          else ConnectionImport.choose(project, found.map { ProjectConnection(it, file, place, false) })
        }
        createActionLabel(DataBundle.message("discover.banner.hide")) { connections.hide(found) }
      }
    }
  }
}
