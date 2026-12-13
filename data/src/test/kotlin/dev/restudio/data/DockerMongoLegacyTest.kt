package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.DockerSupport.cleanup
import dev.restudio.data.DockerSupport.docker
import dev.restudio.data.DockerSupport.freePort
import dev.restudio.data.DockerSupport.retry
import dev.restudio.data.DockerSupport.waitForPort
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.RowEdit
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.MongoDriver
import dev.restudio.data.mongo.LegacyMongoSession
import dev.restudio.data.mongo.MongoDriverChoice

/** The legacy MongoDB driver against MongoDB 3.x servers in Docker. It runs only with `-Prestudio.data.docker=true`. */
class DockerMongoLegacyTest : BasePlatformTestCase() {
  fun `test MongoDB 3_6`() = check("mongo:3.6", "3.6.")

  fun `test MongoDB 3_4`() = check("mongo:3.4", "3.4.")

  private fun check(image: String, version: String) {
    if (!DockerSupport.enabled) return
    val name = "restudio-data-mongo-legacy"
    val port = freePort()
    cleanup(listOf(name)) {
      docker("run", "-d", "--name", name, "-p", "127.0.0.1:$port:27017",
             "-e", "MONGO_INITDB_ROOT_USERNAME=root", "-e", "MONGO_INITDB_ROOT_PASSWORD=secret", image)
      waitForPort(port)
      fun config(driver: MongoDriver) = ConnectionConfig().apply { kind = DataKind.MONGODB; this.port = port; user = "root"; mongoDriver = driver }

      // Auto falls back to the legacy driver. The modern driver alone refuses the old server.
      retry { connect(config(MongoDriver.AUTO)) }.use { assertTrue(it is LegacyMongoSession) }
      val modern = runCatching { connect(config(MongoDriver.MODERN)).close() }
      assertTrue(modern.exceptionOrNull()?.toString(), modern.exceptionOrNull()?.let(MongoDriverChoice::needsLegacy) == true)
      // A wrong password stays an error.
      assertTrue(runCatching { config(MongoDriver.AUTO).kind.adapter().connect(config(MongoDriver.AUTO), "wrong").close() }.isFailure)
      // A connection string works too.
      val url = ConnectionConfig().apply { kind = DataKind.MONGODB; this.url = "mongodb://root:secret@127.0.0.1:$port/shop?authSource=admin"; mongoDriver = MongoDriver.LEGACY }
      connect(url).use { assertEquals(listOf("shop"), it.children(null).map { node -> node.name }) }

      connect(config(MongoDriver.LEGACY)).use { session -> scenario(session, version) }
    }
  }

  private fun scenario(session: DataSession, version: String) {
    fun message(text: String) = (session.execute(text) as QueryResult.Message).text
    fun table(text: String) = session.execute(text) as QueryResult.Table
    session.execute("use shop")
    assertEquals("2 documents inserted ", message("db.orders.insertMany([{customer: 'ada', total: 120, items: [1, 2]}, {customer: 'bob', total: 30, address: {city: 'Paris'}}])"))
    assertEquals("customer_1", message("db.orders.createIndex({customer: 1})"))
    TreeWalk.check(session)
    val databases = session.children(null)
    val shop = databases.single { it.name == "shop" }
    assertEquals("shop", databases.first().name)
    val orders = session.children(shop).single()
    assertEquals(NodeKind.COLLECTION, orders.kind)
    assertEquals(listOf("_id_", "customer_1"), session.children(orders).map { it.name })
    assertEquals("db.orders.find({}).limit(100)", session.previewQuery(orders))
    val all = session.execute(session.previewQuery(orders)!!) as QueryResult.Table
    assertEquals(listOf("_id", "customer", "total", "items", "address"), all.columns)
    assertEquals(listOf("ada", "120", "[1, 2]", null), all.rows[0].drop(1))
    assertEquals("{\"city\": \"Paris\"}", all.rows[1][4])
    assertEquals(listOf(listOf("ada")), table("db.orders.find({total: {\$gt: 100}}, {_id: 0, customer: 1})").rows)
    assertEquals(listOf("bob", "ada"), table("db.orders.find({}).sort({total: 1})").rows.map { it[1] })
    assertEquals(1, table("db.orders.find({}).skip(1).limit(5)").rows.size)
    assertEquals("150", table("db.orders.aggregate([{\$group: {_id: null, sum: {\$sum: '\$total'}}}])").rows.single()[1])
    assertEquals("2", message("db.orders.countDocuments({})"))
    assertEquals("2", message("db.orders.estimatedDocumentCount()"))
    assertEquals(listOf("ada", "bob"), table("db.orders.distinct('customer')").rows.map { it[0] }.sortedBy { it })
    assertEquals("1 documents matched, 1 changed", message("db.orders.updateOne({customer: 'bob'}, {\$set: {total: 35}})"))
    assertEquals("1 documents deleted", message("db.orders.deleteOne({customer: 'bob'})"))
    assertTrue(message("db.orders.insertOne({_id: 7, customer: 'x'})").startsWith("1 documents inserted 7"))
    // A duplicate _id is a write error of the server.
    assertTrue(runCatching { session.execute("db.orders.insertOne({_id: 7})") }.exceptionOrNull()?.message.orEmpty().contains("duplicate key"))
    assertEquals("1 documents deleted", message("db.orders.deleteMany({_id: 7})"))
    val model = session.completionModel()
    assertEquals(listOf("_id", "customer", "total", "items"), model.tables.single { it.name == "orders" }.columns)

    // The result table writes the changes back.
    val found = table("db.orders.find({})")
    val target = found.editTarget!!
    assertEquals(setOf("customer", "total", "items"), target.editableColumns)
    session.applyEdits(target, listOf(RowEdit.Update(mapOf("_id" to found.rows[0][0]), mapOf("total" to "99", "customer" to "Ada L."))))
    assertEquals("Ada L.", table("db.orders.findOne({total: 99})").rows.single()[1])
    assertNull(table("db.orders.aggregate([])").editTarget)
    assertEquals("The index customer_1 is dropped.", message("db.orders.dropIndex('customer_1')"))
    assertEquals("The collection \"orders\" is renamed to \"sales\".", message("db.orders.renameCollection('sales')"))
    assertEquals("1", message("db.sales.find({}).count()"))

    // The collection editor, the console calls and the server tab, as with the modern driver.
    checkMongoEditor(session, version)
  }

  /** Connects with the adapter, as the tool window does. */
  private fun connect(config: ConnectionConfig): DataSession = config.kind.adapter().connect(config, "secret")
}
