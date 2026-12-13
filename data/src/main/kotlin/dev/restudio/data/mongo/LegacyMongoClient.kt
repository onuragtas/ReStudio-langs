package dev.restudio.data.mongo

import com.intellij.openapi.application.PathManager
import dev.restudio.data.DataBundle
import org.bson.BsonArray
import org.bson.BsonDocument
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import javax.net.ssl.SSLContext
import kotlin.io.path.extension
import kotlin.io.path.listDirectoryEntries

/**
 * A client of the legacy MongoDB driver (3.12) for MongoDB 3.x servers.
 *
 * The legacy driver has the same package names as the modern driver. Thus it is in a separate class loader. The parent
 * of that loader is the platform class loader, so the classes of the plugin do not go into it. The calls go through
 * `LegacyBridge` with Extended JSON text. All calls block; do not call them on the EDT.
 */
class LegacyMongoClient private constructor(private val bridge: Any) : AutoCloseable {
  /** Runs [command] on [database] and gives the reply. */
  fun command(database: String, command: BsonDocument): BsonDocument =
    BsonDocument.parse(call(COMMAND, database, command.toJson(MongoJson.EXTENDED)) as String)

  /** The first [limit] documents of a find. */
  fun find(database: String, collection: String, filter: BsonDocument, projection: BsonDocument?, sort: BsonDocument?, skip: Int, limit: Int): List<BsonDocument> =
    list(call(FIND, database, collection, filter.toJson(MongoJson.EXTENDED), projection?.toJson(MongoJson.EXTENDED), sort?.toJson(MongoJson.EXTENDED), skip, limit))

  /** The first [limit] documents of the aggregation [pipeline]. */
  fun aggregate(database: String, collection: String, pipeline: List<BsonDocument>, limit: Int): List<BsonDocument> =
    list(call(AGGREGATE, database, collection, BsonDocument("d", BsonArray(pipeline)).toJson(MongoJson.EXTENDED), limit))

  override fun close() {
    call(CLOSE)
  }

  private fun list(json: Any?): List<BsonDocument> = BsonDocument.parse(json as String).getArray("d").map { it.asDocument() }

  private fun call(method: Method, vararg args: Any?): Any? = unwrap { method.invoke(bridge, *args) }

  /** The connection settings of [open]. A null [connectionString] uses [hosts]. A null [user] sends no credential. */
  data class Settings(
    val connectionString: String?,
    val hosts: List<Pair<String, Int>>,
    val user: String?,
    val authDatabase: String,
    val password: String,
    val sslContext: SSLContext?,
    val invalidHostNameAllowed: Boolean,
    val timeoutSeconds: Int,
  )

  companion object {
    /** A system property with the folder of the legacy jars. The tests set it; the plugin finds the folder itself. */
    private const val DIRECTORY_PROPERTY = "restudio.data.mongoLegacyDir"
    private const val BRIDGE = "dev.restudio.data.mongo.legacy.LegacyBridge"

    private val bridgeClass: Class<*> by lazy {
      val directory = libraryDirectory()
      val jars = if (directory != null && Files.isDirectory(directory)) directory.listDirectoryEntries().filter { it.extension == "jar" } else emptyList()
      if (jars.isEmpty()) error(DataBundle.message("mongo.legacy.error.missing", directory?.toString() ?: "lib/mongo-legacy"))
      val loader = URLClassLoader("restudio-mongo-legacy", jars.sorted().map { it.toUri().toURL() }.toTypedArray(), ClassLoader.getPlatformClassLoader())
      Class.forName(BRIDGE, true, loader)
    }
    private val COMMAND by lazy { bridgeClass.getMethod("command", String::class.java, String::class.java) }
    private val FIND by lazy {
      val s = String::class.java
      bridgeClass.getMethod("find", s, s, s, s, s, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
    }
    private val AGGREGATE by lazy { bridgeClass.getMethod("aggregate", String::class.java, String::class.java, String::class.java, Int::class.javaPrimitiveType) }
    private val CLOSE by lazy { bridgeClass.getMethod("close") }

    /** The folder `lib/mongo-legacy` next to the jar of the plugin, or the folder of the system property. */
    fun libraryDirectory(): Path? {
      System.getProperty(DIRECTORY_PROPERTY)?.let { return Path.of(it) }
      // The plugin class loader of the IDE gives no code source, so the path comes from the class file.
      return PathManager.getJarForClass(LegacyMongoClient::class.java)?.parent?.resolve("mongo-legacy")
    }

    fun open(settings: Settings): LegacyMongoClient {
      val constructor = bridgeClass.getConstructor(
        String::class.java, Array<String>::class.java, IntArray::class.java, String::class.java, String::class.java,
        CharArray::class.java, SSLContext::class.java, Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType,
      )
      val bridge = unwrap {
        constructor.newInstance(
          settings.connectionString, settings.hosts.map { it.first }.toTypedArray(), settings.hosts.map { it.second }.toIntArray(),
          settings.user, settings.authDatabase, settings.password.toCharArray(), settings.sslContext, settings.invalidHostNameAllowed,
          settings.timeoutSeconds,
        )
      }
      return LegacyMongoClient(bridge)
    }

    /** Gives the exception of the legacy driver itself, not the reflection wrapper. */
    private fun <T> unwrap(block: () -> T): T {
      try {
        return block()
      }
      catch (e: InvocationTargetException) {
        throw e.targetException
      }
    }
  }
}
