package dev.restudio.data.ui

import java.nio.file.Path
import java.sql.DriverManager
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/** A connection that the test writes into the IDE config before the IDE starts. */
data class SeedConnection(
  val id: String,
  val name: String,
  val kind: String,
  val file: String = "",
  val host: String = "",
  val port: Int = 0,
  val connectionType: String = "NONE",
  val confirmWrites: Boolean = false,
  val mongoDriver: String = "AUTO",
  val user: String = "",
  val database: String = "",
  /** The login source by its name, for example COMMAND. Empty means the password of the password safe. */
  val login: String = "",
  val loginReference: String = "",
  /** The kubeconfig file and the namespace of a Kubernetes connection. */
  val kubeConfig: String = "",
  val kubeNamespace: String = "",
) {
  companion object {
    /**
     * Writes the connections into `options/restudio-data.xml`. It also keeps the passwords in memory,
     * so that the IDE does not open the macOS keychain.
     */
    fun writeConfig(configDir: Path, connections: List<SeedConnection>) {
      val options = configDir.resolve("options").createDirectories()
      options.resolve("security.xml").writeText("""
        <application>
          <component name="PasswordSafe">
            <option name="PROVIDER" value="MEMORY_ONLY" />
          </component>
        </application>
      """.trimIndent())
      if (connections.isEmpty()) return
      val body = connections.joinToString("\n") { c ->
        val options = buildList {
          add("id" to c.id)
          add("name" to c.name)
          add("kind" to c.kind)
          if (c.file.isNotEmpty()) add("file" to c.file)
          if (c.host.isNotEmpty()) add("host" to c.host)
          if (c.port != 0) add("port" to c.port.toString())
          if (c.connectionType != "NONE") add("connectionType" to c.connectionType)
          if (c.confirmWrites) add("confirmWrites" to "true")
          if (c.user.isNotEmpty()) add("user" to c.user)
          if (c.database.isNotEmpty()) add("database" to c.database)
          if (c.mongoDriver != "AUTO") add("mongoDriver" to c.mongoDriver)
          if (c.login.isNotEmpty()) add("login" to c.login)
          if (c.loginReference.isNotEmpty()) add("loginReference" to c.loginReference)
          if (c.kubeConfig.isNotEmpty()) add("kubeConfig" to c.kubeConfig)
          if (c.kubeNamespace.isNotEmpty()) add("kubeNamespace" to c.kubeNamespace)
        }
        "      <ConnectionConfig>\n" + options.joinToString("\n") { (k, v) -> "        <option name=\"$k\" value=\"${xml(v)}\" />" } + "\n      </ConnectionConfig>"
      }
      options.resolve("restudio-data.xml").writeText("""
        |<application>
        |  <component name="ReStudioDataConnections">
        |    <option name="connections">
        |$body
        |    </option>
        |  </component>
        |</application>
      """.trimMargin())
    }

    private fun xml(text: String) = text.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")
  }
}

/** A SQLite file with the table `orders` and three rows. More [rows] can follow. The test reads the file to check the writes of the IDE. */
class ShopDatabase(dir: Path, rows: Int = 3) {
  val file: Path = dir.resolve("shop.db")

  init {
    sql { statement ->
      statement.executeUpdate("CREATE TABLE orders (id INTEGER PRIMARY KEY, customer TEXT NOT NULL DEFAULT 'new', total REAL)")
      statement.executeUpdate("INSERT INTO orders (customer, total) VALUES ('ada', 10.5), ('bob', 20), ('cem', 30.25)")
      for (i in 4..rows) statement.executeUpdate("INSERT INTO orders (customer, total) VALUES ('customer $i', $i)")
    }
  }

  fun count(where: String = "1=1"): Int = sql { statement ->
    statement.executeQuery("SELECT COUNT(*) FROM orders WHERE $where").use { it.next(); it.getInt(1) }
  }

  fun tables(): List<String> = sql { statement ->
    statement.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name").use { rows ->
      buildList { while (rows.next()) add(rows.getString(1)) }
    }
  }

  /** The first cell of the first row of [query]. */
  fun value(query: String): String? = sql { statement -> statement.executeQuery(query).use { it.next(); it.getString(1) } }

  fun execute(text: String) = sql { it.executeUpdate(text) }

  private fun <T> sql(block: (java.sql.Statement) -> T): T =
    DriverManager.getConnection("jdbc:sqlite:$file").use { connection -> connection.createStatement().use(block) }
}
