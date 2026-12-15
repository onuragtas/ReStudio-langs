package dev.restudio.gitflow.ui

import com.intellij.dvcs.DvcsUtil
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NlsContexts
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.platform.ide.progress.withBackgroundProgress
import dev.restudio.gitflow.FlowException
import dev.restudio.gitflow.GitflowBundle
import git4idea.repo.GitRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/** Runs the operations in the background and tells the user about the result. */
@Service(Service.Level.PROJECT)
class FlowRunner(private val project: Project, val scope: CoroutineScope) {
  /** True while an operation changes the repository. A second one must wait. */
  @Volatile
  var isBusy: Boolean = false
    private set

  /** Runs [work], which changes the branches or the files, and then [done] on the EDT. */
  fun change(title: @NlsContexts.ProgressTitle String, repository: GitRepository, work: () -> Boolean, done: () -> Unit): Job {
    FileDocumentManager.getInstance().saveAllDocuments()
    isBusy = true
    return scope.launch {
      try {
        val finished = withBackgroundProgress(project, title, cancellable = false) {
          withContext(Dispatchers.IO) {
            try {
              DvcsUtil.workingTreeChangeStarted(project, title).use { work() }
            }
            finally {
              VfsUtil.markDirtyAndRefresh(false, true, false, repository.root)
              repository.update()
            }
          }
        }
        withContext(Dispatchers.EDT) {
          if (finished) done() else notify(GitflowBundle.message("notify.cancelled"), NotificationType.WARNING)
        }
      }
      catch (e: FlowException) {
        notify(e.message.orEmpty(), NotificationType.ERROR)
      }
      finally {
        isBusy = false
      }
    }
  }

  /** Runs [work], which only reads. The caller gets the error. */
  suspend fun <T> read(title: @NlsContexts.ProgressTitle String, work: () -> T): T =
    withBackgroundProgress(project, title) { runInterruptible(Dispatchers.IO) { work() } }

  fun notify(text: @NlsContexts.NotificationContent String, type: NotificationType, vararg actions: Pair<String, () -> Unit>) {
    val notification = NotificationGroupManager.getInstance().getNotificationGroup("ReStudio Gitflow")
      .createNotification(GitflowBundle.message("notify.title"), StringUtil.escapeXmlEntities(text).replace("\n", "<br>"), type)
    for ((name, action) in actions) {
      notification.addAction(NotificationAction.createSimpleExpiring(name, action))
    }
    notification.notify(project)
  }

  companion object {
    fun getInstance(project: Project): FlowRunner = project.service()
  }
}
