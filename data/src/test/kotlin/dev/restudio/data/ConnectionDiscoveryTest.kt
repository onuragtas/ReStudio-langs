package dev.restudio.data

import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.EditorNotificationPanel
import dev.restudio.data.discover.ConnectionBanner
import dev.restudio.data.discover.ConnectionImport
import dev.restudio.data.discover.ConnectionScanner
import dev.restudio.data.discover.ImportConnectionsDialog
import dev.restudio.data.discover.ProjectConnection
import dev.restudio.data.discover.ProjectConnections
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataPasswords
import dev.restudio.data.mongo.MongoAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import java.nio.file.Files
import java.nio.file.Path

/** The suggestions in the editor, the scan of the project and the import. */
class ConnectionDiscoveryTest : BasePlatformTestCase() {
  override fun tearDown() {
    try {
      DataConnections.getInstance().all.forEach { DataConnections.getInstance().remove(it.id) }
    }
    finally {
      super.tearDown()
    }
  }

  /** The icons in the gutter. `findAllGutters` counts an icon of an external annotator two times. */
  private fun gutters(): List<String> {
    myFixture.doHighlighting()
    return DocumentMarkupModel.forDocument(myFixture.editor.document, project, true).allHighlighters
      .mapNotNull { it.gutterIconRenderer?.tooltipText }.filter { it.startsWith("Add ") }
  }

  private fun banner(): String? {
    val file = myFixture.file.virtualFile
    val editor = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).getSelectedEditor(file)!!
    return (ConnectionBanner().collectNotificationData(project, file)?.apply(editor) as? EditorNotificationPanel)?.text
  }

  private fun scanProject(): List<ProjectConnection> {
    val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).async { ProjectConnections.getInstance(project).scanProject() }
    PlatformTestUtil.waitWithEventsDispatching("The scan ends", { job.isCompleted }, 30)
    return runBlocking { job.await() }
  }

  fun `test editor suggests a new connection until it is saved`() {
    myFixture.configureByText("main.py", "import x\nDSN = 'postgresql://app:secret1@db.lan/shop'\n")
    assertEquals(listOf("Add PostgreSQL db.lan:5432/shop to Databases"), gutters())
    assertEquals("PostgreSQL connection db.lan:5432/shop is not in Databases.", banner())
    myFixture.editor.caretModel.moveToOffset(myFixture.file.text.indexOf("app:"))
    assertNotNull(myFixture.findSingleIntention("Add to Databases…"))

    val found = ConnectionScanner.scan("main.py", myFixture.file.text)
    ConnectionImport.saveAll(project, found.map { it to "shop" })
    val saved = DataConnections.getInstance().all.single()
    assertEquals(project.name, saved.group)
    assertEquals("app", saved.user)
    PlatformTestUtil.waitWithEventsDispatching("The password is saved", { DataPasswords.get(saved.id) == "secret1" }, 10)
    assertEmpty(gutters())
    assertNull(banner())
  }

  fun `test an added connection does not come back`() {
    val line = "define('MONGO_STATS_HOST','mongodb://m1.lan:27017/?replicaSet=rs0');"
    myFixture.configureByText("a.php", "<?php if(!defined('MONGO_STATS_HOST')) $line")
    assertEquals(1, gutters().size)
    val found = ConnectionScanner.scan("a.php", myFixture.file.text).single()
    // The user changes the address to a tunnel, and adds a user.
    val config = found.config.copy().apply { url = "mongodb://127.0.0.1:37017/"; user = "reader" }
    ConnectionImport.save(project, listOf(ConnectionImport.New(config, null, found)))
    assertEmpty(gutters())
    assertNull(banner())
    // The same line in another file is also known. Without the connection, the suggestion is back.
    myFixture.configureByText("b.php", "<?php $line")
    assertEmpty(gutters())
    DataConnections.getInstance().remove(DataConnections.getInstance().all.single().id)
    assertEquals(1, gutters().size)
  }

  fun `test hide removes the bar and keeps the icon`() {
    myFixture.configureByText("app.env", "DATABASE_URL=mysql://a:b@m.lan/x\nREDIS_URL=redis://r.lan")
    assertEquals(2, gutters().size)
    assertEquals("2 connections of this file are not in Databases.", banner())
    val connections = ProjectConnections.getInstance(project)
    connections.hide(ConnectionScanner.scan("app.env", myFixture.file.text))
    assertNull(banner())
    assertEquals(2, gutters().size)
    // A new address comes back.
    myFixture.configureByText("app.env", "DATABASE_URL=mysql://a:b@m2.lan/x")
    gutters()
    assertEquals("MySQL / MariaDB connection m2.lan:3306/x is not in Databases.", banner())
  }

  fun `test scan of the project`() {
    myFixture.addFileToProject("svc/.env", "DB_PASSWORD=fromenv\nDATABASE_URL=postgres://app:secret1@db:5432/shop")
    myFixture.addFileToProject("svc/.env.example", "DATABASE_URL=postgres://u:p@template.lan/shop")
    myFixture.addFileToProject("svc/compose.yml", "services:\n  db:\n    image: postgres\n    environment:\n      POSTGRES_USER: app\n      POSTGRES_DB: shop\n    ports: ['55432:5432']")
    myFixture.addFileToProject("svc/sub/main.go", "a := \"postgres://app@localhost:55432/shop\"\nb := \"redis://r.lan:6379\"")
    myFixture.addFileToProject("svc/node_modules/x/a.js", "x = 'redis://no.lan:6379'")
    myFixture.addFileToProject("svc/tests/a.js", "x = 'mongodb://t.lan/x'")
    myFixture.addFileToProject("svc/saved.php", "<?php \$x = 'mysql://u@saved.lan/x';")
    DataConnections.getInstance().save(ConnectionConfig().apply { name = "s"; kind = dev.restudio.data.model.DataKind.MYSQL; url = "jdbc:mysql://saved.lan:3306/x" })

    val all = scanProject().filter { it.place.startsWith("svc/") }
    assertEquals(listOf("svc/.env:2 localhost:55432/shop secret1", "svc/sub/main.go:2 r.lan:6379 null", "svc/tests/a.js:1 t.lan:27017/x null"),
                 all.map { "${it.place} ${it.found.config.location()} ${it.found.password}" })

    val dialog = ImportConnectionsDialog(project, all)
    Disposer.register(testRootDisposable, dialog.disposable)
    assertEquals(listOf("shop", "Redis"), dialog.selected.map { it.second })
    dialog.model.setValueAt("my shop", 0, 1)
    dialog.model.setValueAt(false, 1, 0)
    assertEquals(listOf("my shop"), dialog.selected.map { it.second })
    for (row in 0 until dialog.model.rowCount) for (column in 0 until dialog.model.columnCount) assertFalse(dialog.model.getValueAt(row, column).toString().contains("secret1"))
  }

  fun `test names stay different`() {
    val found = ConnectionScanner.scan(".env", "A_URL=postgres://a.lan/shop\nB_URL=postgres://b.lan/shop")
    ConnectionImport.saveAll(project, found.map { it to "shop" })
    assertEquals(listOf("shop", "shop (b.lan)"), DataConnections.getInstance().all.map { it.name })
  }

  fun `test names of servers without a database`() {
    val found = ConnectionScanner.scan("a.php", "<?php define('A', 'mongodb://a.lan/?replicaSet=x'); define('B', 'mongodb://b.lan/?replicaSet=x');")
    ConnectionImport.saveAll(project, found.map { it to it.config.name })
    assertEquals(listOf("MongoDB", "MongoDB (b.lan)"), DataConnections.getInstance().all.map { it.name })
  }

  fun `test database of the MongoDB user`() {
    assertEquals("admin", MongoAdapter.authDatabase(null))
    assertEquals("admin", MongoAdapter.authDatabase("mongodb://h/shop"))
    assertEquals("shop", MongoAdapter.authDatabase("mongodb://h/shop?a=b&authSource=shop"))
  }

  /** Prints what the scan finds in real folders, without the passwords. Set RESTUDIO_DISCOVER to the folders. */
  fun `test real folders`() {
    val folders = System.getenv("RESTUDIO_DISCOVER")?.split(':') ?: return
    for (folder in folders) {
      val root = Path.of(folder)
      val start = System.nanoTime()
      var files = 0
      val result = ArrayList<String>()
      Files.walkFileTree(root, object : java.nio.file.SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: java.nio.file.attribute.BasicFileAttributes) =
          if (dir.fileName.toString() in setOf("node_modules", "vendor", ".git", "build", "target", "dist", ".venv", "out")) java.nio.file.FileVisitResult.SKIP_SUBTREE else java.nio.file.FileVisitResult.CONTINUE
        override fun visitFile(file: Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
          if (attrs.isRegularFile && attrs.size() < ConnectionScanner.MAX_SIZE && ConnectionScanner.reads(file.fileName.toString())) {
            files++
            val text = String(Files.readAllBytes(file), Charsets.UTF_8)
            for (one in ConnectionScanner.scan(file.fileName.toString(), text)) {
              result += "${root.relativize(file)}:${text.substring(0, one.start).count { it == '\n' } + 1} $one ${one.note}"
            }
          }
          return java.nio.file.FileVisitResult.CONTINUE
        }
        override fun visitFileFailed(file: Path, exc: java.io.IOException) = java.nio.file.FileVisitResult.CONTINUE
      })
      println("DISCOVER $folder: $files files, ${(System.nanoTime() - start) / 1_000_000} ms, ${result.size} found")
      result.forEach { println("DISCOVER   $it") }
    }
  }
}
