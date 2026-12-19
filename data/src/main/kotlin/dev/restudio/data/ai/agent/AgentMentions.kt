package dev.restudio.data.ai.agent

import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import java.nio.file.Path

/** The project files that the "@" list in the agent input shows. */
object AgentMentions {
  /** The list stops at this count, so a very large project does not slow the input. */
  const val MAX_FILES = 20_000

  /** The paths of the content files of [project] relative to [base], sorted. Call it in a read action. */
  fun files(project: Project, base: Path): List<String> {
    val paths = ArrayList<String>()
    ProjectFileIndex.getInstance(project).iterateContent { file ->
      if (!file.isDirectory) relative(base, file)?.let(paths::add)
      paths.size < MAX_FILES
    }
    return sort(paths)
  }

  /** Sorts [paths]: the short paths first, so the files at the project root come before the deep ones. */
  fun sort(paths: Collection<String>): List<String> = paths.distinct().sortedWith(compareBy({ it.count { c -> c == '/' } }, { it }))

  private fun relative(base: Path, file: VirtualFile): String? {
    val path = runCatching { file.toNioPath() }.getOrNull() ?: return null
    if (!path.startsWith(base)) return null
    return base.relativize(path).toString().replace('\\', '/').ifEmpty { null }
  }
}
