package dev.restudio.data

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.ai.AiException
import dev.restudio.data.ai.AiRequest
import dev.restudio.data.discover.ConnectionScanner
import dev.restudio.data.discover.EnvironmentPrompt
import dev.restudio.data.discover.EnvironmentWords
import dev.restudio.data.discover.ImportConnectionsDialog
import dev.restudio.data.discover.ProjectConnection
import dev.restudio.data.discover.Reachability
import dev.restudio.data.discover.ReachabilityCheck
import dev.restudio.data.discover.ScanContext
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.ConnectionType
import dev.restudio.data.model.DataKind
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files

/** The environments and the check of the servers in the list of the found connections. */
class ConnectionImportDialogTest : BasePlatformTestCase() {
  private val text = """
    MAIN_URL=postgres://app:secret1@db01.lan/shop
    QA_URL=postgres://app:secret1@db02.lan/shop
    LIVE_URL=postgres://app:secret1@db03.lan/shop
    OLD_URL=postgres://app:secret1@db04.lan/shop
  """.trimIndent()

  private fun found(): List<ProjectConnection> {
    val file = myFixture.addFileToProject("svc/.env", text).virtualFile
    return ConnectionScanner.scan(".env", text).map { ProjectConnection(it, file, "svc/.env:1", false) }
  }

  private fun dialog(check: (ConnectionConfig) -> Reachability = { Reachability.REACHABLE }, ask: (AiRequest) -> String = { "[]" }): ImportConnectionsDialog =
    ImportConnectionsDialog(project, found(), check) { request, _ -> ask(request) }.also { Disposer.register(testRootDisposable, it.disposable) }

  private fun readError(answer: String): Throwable? = runCatching { EnvironmentPrompt.read(answer, 2) }.exceptionOrNull()

  private fun column(dialog: ImportConnectionsDialog, column: Int) = (0 until dialog.model.rowCount).map { dialog.model.getValueAt(it, column).toString() }

  fun `test an unreachable server loses its check mark`() {
    val dialog = dialog({ if (it.host == "db02.lan") Reachability.CLOSED else if (it.host == "db04.lan") Reachability.UNKNOWN_HOST else Reachability.REACHABLE })
    assertEquals(List(4) { "Checking…" }, column(dialog, ImportConnectionsDialog.STATUS))
    dialog.model.setValueAt(true, 3, ImportConnectionsDialog.CHOSEN)
    dialog.checkServers()
    PlatformTestUtil.waitWithEventsDispatching("The check ends", { "Checking…" !in column(dialog, ImportConnectionsDialog.STATUS) }, 10)
    assertEquals(listOf("Reachable", "Closed", "Reachable", "Unknown host"), column(dialog, ImportConnectionsDialog.STATUS))
    // The user selected the last row, so it stays.
    assertEquals(listOf("db01.lan", "db03.lan", "db04.lan"), dialog.selected.map { it.first.config.host })
  }

  fun `test the AI finds the environments and gets no secret`() {
    val requests = ArrayList<AiRequest>()
    val dialog = dialog(ask = { request ->
      requests += request
      """Here: ```json
        [{"id":0,"environment":"prod","reason":"db01 is the main server"},{"id":1,"environment":"DEV"},{"id":2,"environment":"TEST"},
         {"id":3,"environment":"STAGING"},{"id":9,"environment":"DEV"}]
        ```""".trimIndent()
    })
    assertEquals(listOf("NONE", "TEST", "PROD", "NONE"), column(dialog, ImportConnectionsDialog.TYPE))
    dialog.model.setValueAt(ConnectionType.TEST, 1, ImportConnectionsDialog.TYPE)
    dialog.findEnvironments()
    PlatformTestUtil.waitWithEventsDispatching("The AI answers", { column(dialog, ImportConnectionsDialog.TYPE)[0] == "PROD" }, 10)
    // The choice of the user and PROD stay.
    assertEquals(listOf("PROD", "TEST", "PROD", "STAGING"), column(dialog, ImportConnectionsDialog.TYPE))
    val first = dialog.selected.first().first.config
    assertTrue(first.readOnly && first.confirmWrites)
    assertFalse(dialog.selected.last().first.config.readOnly)

    val sent = requests.single()
    val all = sent.system + sent.user
    assertFalse(all, "secret1" in all || "\"app\"" in all || "app:" in all)
    for (part in listOf("db01.lan:5432", "shop", "svc/.env:1", "QA_URL")) assertTrue(part, part in sent.user)
  }

  fun `test answers without a list`() {
    // A lambda in a function with a name that starts with "test" looks like a test to JUnit 3.
    assertTrue(readError("I do not know") is AiException)
    assertEquals(setOf(1), EnvironmentPrompt.read("""[{"id":1,"environment":"DEV"},{"id":0,"environment":"MOON"},3,{"id":"x"}]""", 2).keys)
  }

  fun `test environment of names, settings and folders`() {
    for ((name, type) in mapOf("db-prod-01.lan" to "PROD", "pre-prod-db" to "STAGING", "preprodDb" to "STAGING", "non-prod.db" to "TEST", "STG_DB_HOST" to "STAGING",
                               "uat.db.lan" to "TEST", "devDatabase" to "DEV", "product-db" to "NONE", "latest" to "NONE", "delivery" to "NONE")) {
      assertEquals(name, type, EnvironmentWords.of(name).name)
    }
    fun type(file: String, text: String, vararg folders: String) =
      ConnectionScanner.scan(file, text, ScanContext.of(null, emptyList(), folders.toList())).joinToString { it.config.connectionType.name }
    val url = "DATABASE_URL=postgres://u@db.lan/shop"
    assertEquals("NONE", type(".env", url))
    assertEquals("PROD", type(".env", url, "production", "deploy"))
    assertEquals("STAGING", type(".env", "STAGING_$url"))
    assertEquals("DEV", type(".env", "DATABASE_URL=postgres://u@localhost/shop"))
    assertEquals("PROD", type(".env", "DATABASE_URL=postgres://u@localhost/shop", "prod"))
    // A `.local` domain is an internal network, not this computer.
    assertEquals("NONE", type(".env", "DATABASE_URL=postgres://u@db.corp.local/shop"))
    assertEquals("DEV, PROD", type("database.yml", "development:\n  adapter: postgresql\n  host: a.lan\n  database: x\nproduction:\n  adapter: postgresql\n  host: b.lan\n  database: x\n"))
    assertEquals("PROD", type("a.php", "<?php\ndefine('PROD_DB', 'mysql://u@b.lan/x');"))
    assertEquals("PROD_DB", ConnectionScanner.scan("a.php", "<?php\ndefine('PROD_DB', 'mysql://u@b.lan/x');").single().setting)
    assertEquals("dsn", ConnectionScanner.scan("a.go", "package a\nvar dsn = \"mysql://u@b.lan/x\"").single().setting)
  }

  fun `test check of real sockets`() {
    val closed = ServerSocket(0).use { it.localPort }
    ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
      val open = server.localPort
      fun check(kind: DataKind, host: String = "", port: Int = 0, url: String = "", file: String = "") =
        ReachabilityCheck.check(ConnectionConfig().also { it.kind = kind; it.host = host; it.port = port; it.url = url; it.file = file }, 1000)
      assertEquals(Reachability.REACHABLE, check(DataKind.POSTGRESQL, "127.0.0.1", open))
      assertEquals(Reachability.CLOSED, check(DataKind.POSTGRESQL, "127.0.0.1", closed))
      assertEquals(Reachability.UNKNOWN_HOST, check(DataKind.MYSQL, "nothing.invalid", 3306))
      assertEquals(Reachability.NOT_CHECKED, check(DataKind.MYSQL, "", 3306))
      // One node of a cluster is sufficient.
      assertEquals(Reachability.REACHABLE, check(DataKind.KAFKA, "127.0.0.1:$closed,127.0.0.1:$open", 9092))
      assertEquals(Reachability.REACHABLE, check(DataKind.ELASTICSEARCH, "http://127.0.0.1:$open/", 9200))
      for (url in listOf("mongodb://u@127.0.0.1:$closed,127.0.0.1:%d/x?replicaSet=a", "jdbc:postgresql://127.0.0.1:%d/shop?ssl=true", "jdbc:sqlserver://127.0.0.1\\main:%d;databaseName=x",
                         "jdbc:oracle:thin:@127.0.0.1:%d:XE", "jdbc:oracle:thin:@//127.0.0.1:%d/XE", "redis://127.0.0.1:%d/1")) {
        val kind = DataKind.entries.first { kind -> kind.urlSchemes.any { url.startsWith(it) } }
        assertEquals(url, Reachability.REACHABLE, check(kind, url = url.format(open)))
        assertEquals(url, Reachability.CLOSED, check(kind, url = url.format(closed)))
      }
    }
    assertEquals(Reachability.UNKNOWN_HOST, ReachabilityCheck.check(ConnectionConfig().also { it.kind = DataKind.MONGODB; it.url = "mongodb+srv://u@nothing.invalid/x" }))
    val file = Files.createTempFile("data", ".db")
    try {
      val sqlite = ConnectionConfig().also { it.kind = DataKind.SQLITE; it.file = file.toString() }
      assertEquals(Reachability.REACHABLE, ReachabilityCheck.check(sqlite))
    }
    finally {
      Files.delete(file)
    }
  }
}
