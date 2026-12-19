package dev.restudio.data.ai

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diff.impl.patch.IdeaTextPatchBuilder
import com.intellij.openapi.diff.impl.patch.UnifiedDiffWriter
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.platform.ide.progress.withBackgroundProgress
import dev.restudio.data.DataBundle
import dev.restudio.data.model.DataSessions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.StringWriter
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** The uncommitted changes of the version control of the IDE, as a unified diff for an AI prompt. */
object VcsChanges {
  /** The most characters of a diff in a prompt. */
  const val MAX_DIFF_CHARS = 40_000

  /** The changes of the project under [folder], or all changes when [folder] is null. */
  fun changes(project: Project, folder: Path? = null): List<Change> =
    ChangeListManager.getInstance(project).allChanges.filter { change -> folder == null || paths(change).any { it.startsWith(folder) } }

  /** The new files that the version control does not track yet, under [folder]. */
  fun unversioned(project: Project, folder: Path? = null): List<FilePath> =
    ChangeListManager.getInstance(project).unversionedFilesPaths.filter { folder == null || it.ioFile.toPath().startsWith(folder) }

  /**
   * The unified diff of [changes] and the names of the [unversioned] files, relative to [root]. A long diff gets a
   * fair part for each file, so the prompt shows each changed file. Do not call it on the EDT.
   */
  fun diff(project: Project, root: Path, changes: Collection<Change>, unversioned: Collection<FilePath> = emptyList(), maxChars: Int = MAX_DIFF_CHARS): String {
    val text = StringWriter()
    if (changes.isNotEmpty()) {
      val patches = IdeaTextPatchBuilder.buildPatch(project, changes, root, false, true)
      UnifiedDiffWriter.write(project, root, patches, text, "\n", null, null)
    }
    val files = unversioned.joinToString("") { "New file that the version control does not track: ${relative(root, it.ioFile.toPath())}\n" }
    return limit(clean(text.toString()), maxChars - files.length.coerceAtMost(maxChars / 4)) + files.take(maxChars / 4)
  }

  /** [diff] without the lines that only the patch tools of the IDE read, such as the charset of a file. */
  fun clean(diff: String): String {
    var additional = false
    return diff.lineSequence().filter { line ->
      when {
        line == "IDEA additional info:" -> { additional = true; false }
        additional && (line.startsWith("Subsystem: ") || line.startsWith("<+>")) -> false
        else -> { additional = false; true }
      }
    }.joinToString("\n")
  }

  /**
   * Cuts [diff] to about [maxChars]. Each file section, which starts with an `Index:` line, gets a fair part. A cut
   * section ends with a line that tells how many lines are cut.
   */
  fun limit(diff: String, maxChars: Int): String {
    if (diff.length <= maxChars) return diff
    val sections = mutableListOf<StringBuilder>()
    for (line in diff.removeSuffix("\n").lineSequence()) {
      if (line.startsWith("Index: ") || sections.isEmpty()) sections.add(StringBuilder())
      sections.last().append(line).append('\n')
    }
    var left = maxChars
    val result = StringBuilder()
    // The short sections first take their full length, so the long sections share the rest.
    val budgets = IntArray(sections.size)
    val order = sections.indices.sortedBy { sections[it].length }
    for ((done, index) in order.withIndex()) {
      val share = left / (sections.size - done)
      budgets[index] = minOf(sections[index].length, share)
      left -= budgets[index]
    }
    for ((index, section) in sections.withIndex()) {
      if (section.length <= budgets[index]) {
        result.append(section)
        continue
      }
      val kept = section.substring(0, budgets[index]).substringBeforeLast('\n') + "\n"
      val cut = section.substring(kept.length).count { it == '\n' }
      result.append(kept).append("[$cut more lines of this file are cut.]\n")
    }
    return result.toString()
  }

  /** The subjects of the last commits of the git repository in [root], newest first. Empty when there is no git. */
  fun recentSubjects(root: Path, count: Int = 10): List<String> = runCatching {
    if (!root.resolve(".git").toFile().exists()) return emptyList()
    val process = ProcessBuilder("git", "log", "-n", count.toString(), "--format=%s").directory(root.toFile()).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    if (!process.waitFor(10, TimeUnit.SECONDS) || process.exitValue() != 0) emptyList()
    else output.lines().map { it.trim() }.filter { it.isNotEmpty() }
  }.getOrDefault(emptyList())

  private fun paths(change: Change): List<Path> =
    listOfNotNull(change.beforeRevision?.file?.ioFile?.toPath(), change.afterRevision?.file?.ioFile?.toPath())

  private fun relative(root: Path, file: Path): String =
    if (file.startsWith(root)) root.relativize(file).toString().replace('\\', '/') else file.toString()
}

/**
 * Writes the commit message of the selected changes with the AI. It is in the toolbar of the commit message. The
 * message that the user typed before is a hint for the AI.
 */
class GenerateCommitMessageAction : DumbAwareAction(AllIcons.Actions.Lightning) {
  override fun update(e: AnActionEvent) {
    e.presentation.isEnabledAndVisible = e.project != null && e.getData(VcsDataKeys.COMMIT_WORKFLOW_UI) != null
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    val workflow = e.getData(VcsDataKeys.COMMIT_WORKFLOW_UI) ?: return
    val title = DataBundle.message("ai.commit.title")
    if (!AiSettings.enabled) {
      Messages.showInfoMessage(project, DataBundle.message("ai.off"), title)
      return
    }
    // When the user selected no change, the message describes all shown changes, like the commit of all changes.
    val included = workflow.getIncludedChanges()
    val unversioned = workflow.getIncludedUnversionedFiles()
    val changes = if (included.isEmpty() && unversioned.isEmpty()) workflow.getDisplayedChanges() else included
    if (changes.isEmpty() && unversioned.isEmpty()) {
      Messages.showInfoMessage(project, DataBundle.message("ai.commit.empty"), title)
      return
    }
    val root = project.basePath?.let { Path.of(it) } ?: project.guessProjectDir()?.toNioPath() ?: return
    val messageUi = workflow.commitMessageUi
    val hint = messageUi.text.trim()
    messageUi.startLoading()
    DataSessions.getInstance(project).scope.launch {
      try {
        withBackgroundProgress(project, DataBundle.message("ai.commit.progress")) {
          val job = currentCoroutineContext().job
          val request = withContext(Dispatchers.IO) {
            AiPrompts.commitMessage(VcsChanges.diff(project, root, changes, unversioned), VcsChanges.recentSubjects(root), hint)
          }
          val answer = StringBuilder()
          withContext(Dispatchers.IO) {
            AiClient.fromSettings().complete(request, { !job.isActive }) { part ->
              answer.append(part)
              val shown = AiText.commitMessage(answer.toString())
              ApplicationManager.getApplication().invokeLater { messageUi.text = shown }
            }
          }
          withContext(Dispatchers.EDT) {
            val message = AiText.commitMessage(answer.toString())
            if (message.isNotEmpty()) messageUi.text = message
            else messageUi.text = hint
          }
        }
      }
      catch (e: CancellationException) {
        withContext(Dispatchers.EDT + kotlinx.coroutines.NonCancellable) { messageUi.text = hint }
        throw e
      }
      catch (e: Exception) {
        withContext(Dispatchers.EDT) {
          messageUi.text = hint
          Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, title)
        }
      }
      finally {
        withContext(Dispatchers.EDT + kotlinx.coroutines.NonCancellable) { messageUi.stopLoading() }
      }
    }
  }

  override fun getActionUpdateThread() = ActionUpdateThread.BGT
}
