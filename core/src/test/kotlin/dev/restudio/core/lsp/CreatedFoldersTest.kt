package dev.restudio.core.lsp

import com.google.gson.JsonParser
import com.redhat.devtools.lsp4ij.features.files.watcher.FileSystemWatcherManager
import org.eclipse.lsp4j.Registration
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CreatedFoldersTest {
  @get:Rule
  val temp = TemporaryFolder()

  private val root get() = temp.root.toPath().toRealPath()

  private fun watch(id: String, watchers: String) =
    Registration(id, "workspace/didChangeWatchedFiles", JsonParser.parseString("""{"watchers": [$watchers]}"""))

  @Test
  fun `a server gets only the files of a new folder that it watches`() {
    for (name in listOf("obj/project.assets.json", "obj/Shop.dll", "Tools/Wrench.cs", "Tools/.git/Hidden.cs")) {
      root.resolve(name).also { it.parent.toFile().mkdirs() }.toFile().writeText("")
    }
    val watched = WatchedFiles(FileSystemWatcherManager(root))
    watched.register(watch("assets", """{"globPattern": {"baseUri": "${root.resolve("obj").toUri()}", "pattern": "*.json"}}"""))
    watched.register(watch("code", """{"globPattern": "**/*.cs"}"""))
    watched.register(watch("delete", """{"globPattern": "**/*.dll", "kind": 4}"""))

    fun created() = CreatedFolders.filesIn(root).filter(watched::isCreateWatched).map { it.path.substringAfterLast('/') }.sorted()
    assertEquals(listOf("Wrench.cs", "project.assets.json"), created())
    watched.unregister("code")
    assertEquals(listOf("project.assets.json"), created())
  }

  @Test
  fun `the base folder of a pattern is known`() {
    val registration = watch("assets", """{"globPattern": {"baseUri": "${root.toUri()}", "pattern": "*.json"}}, {"globPattern": "**/*.cs"}""")
    assertEquals(listOf(root), WatchedFiles.baseFolders(registration))
  }
}
