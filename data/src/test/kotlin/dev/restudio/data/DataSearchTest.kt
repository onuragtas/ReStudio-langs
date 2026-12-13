@file:Suppress("DEPRECATION")

package dev.restudio.data

import com.intellij.ide.actions.searcheverywhere.FoundItemDescriptor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.DataSessions
import dev.restudio.data.redis.RedisSession
import dev.restudio.data.search.ConnectionIndex
import dev.restudio.data.search.DataObjectIndexStore
import dev.restudio.data.search.DataObjectIndexer
import dev.restudio.data.search.DataObjectMatcher
import dev.restudio.data.search.DataSearchContributor
import dev.restudio.data.search.DataSearchIndex
import dev.restudio.data.search.IndexedObject
import dev.restudio.data.ui.DataExplorer
import dev.restudio.data.ui.DataObjectNavigation
import dev.restudio.data.ui.NodeItem
import dev.restudio.data.ui.TableDataFile
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import javax.swing.tree.DefaultMutableTreeNode

/** The search index of the "Database" tab of Search Everywhere: the matcher, the file form, and a SQLite database. */
class DataSearchTest : BasePlatformTestCase() {
  private var config: ConnectionConfig? = null

  override fun tearDown() {
    try {
      FileEditorManager.getInstance(project).openFiles.forEach { FileEditorManager.getInstance(project).closeFile(it) }
      config?.let { config ->
        runBlocking { DataSessions.getInstance(project).disconnect(config.id) }
        DataConnections.getInstance().remove(config.id)
      }
    }
    finally {
      super.tearDown()
    }
  }

  fun `test the match order is exact, prefix, word start, substring`() {
    assertNull(DataObjectMatcher.weight("xyz", "orders"))
    assertNull(DataObjectMatcher.weight(" ", "orders"))
    val exact = DataObjectMatcher.weight("Orders", "orders")!!
    val prefix = DataObjectMatcher.weight("ord", "orders")!!
    val wordStart = DataObjectMatcher.weight("ord", "big_orders")!!
    val substring = DataObjectMatcher.weight("rde", "orders")!!
    assertTrue(exact > prefix)
    assertTrue(prefix > wordStart)
    assertTrue(wordStart > substring)
    // A long prefix match stays above a short substring match.
    assertTrue(DataObjectMatcher.weight("ord", "order_items_of_the_last_year_with_a_long_name")!! > DataObjectMatcher.weight("rd", "ord")!!)
    // A shorter name of the same class comes first.
    assertTrue(DataObjectMatcher.weight("ord", "orders")!! > DataObjectMatcher.weight("ord", "order_items")!!)
  }

  fun `test a pattern with a dot matches the qualified name`() {
    val sales = DataNode(NodeKind.SCHEMA, "sales")
    val orders = IndexedObject(DataNode(NodeKind.TABLE, "orders"), listOf(sales, DataNode(NodeKind.FOLDER, "tables")))
    assertEquals("sales.orders", orders.qualifiedName)
    assertNotNull(DataObjectMatcher.weight("sales.ord", orders))
    assertNull(DataObjectMatcher.weight("hr.ord", orders))
  }

  fun `test the Redis keys make the key groups of the tree`() {
    val objects = DataObjectIndexer.redisObjects(listOf("user:1:name", "user:1:profile", "plain", "queue:jobs"))
    assertEquals(listOf("queue:", "user:", "user:1:", "plain", "queue:jobs", "user:1:name", "user:1:profile"), objects.map { it.searchName })
    val profile = objects.single { it.searchName == "user:1:profile" }
    assertEquals(NodeKind.KEY, profile.node.kind)
    assertEquals("profile", profile.node.name)
    assertEquals("user:1:profile", profile.node.path[RedisSession.KEY])
    assertEquals(listOf("user", "1"), profile.trail.map { it.name })
    assertEquals("user:1:", profile.trail.last().path[RedisSession.PREFIX])
    assertTrue(objects.single { it.searchName == "user:" }.trail.isEmpty())
  }

  fun `test the store saves and loads an index`() {
    val dir = Files.createTempDirectory("restudio-index")
    val store = DataObjectIndexStore(dir)
    val schema = DataNode(NodeKind.SCHEMA, "sales", mapOf("schema" to "sales"))
    val table = DataNode(NodeKind.TABLE, "orders \"quoted\" ğ", mapOf("schema" to "sales", "table" to "orders"))
    val key = DataNode(NodeKind.KEY, "name", mapOf(RedisSession.KEY to "user:name"), leaf = true)
    val index = ConnectionIndex("a/b id", 42, listOf(IndexedObject(schema, emptyList()), IndexedObject(table, listOf(schema)), IndexedObject(key, emptyList())), true)
    assertNull(store.load(index.connectionId))
    store.save(index)
    assertEquals(index, store.load(index.connectionId))
    assertEquals(1, store.connectionIds().size)
    // A broken file gives no index, not an error.
    Files.writeString(dir.resolve(store.connectionIds().single() + ".json"), "{broken")
    assertNull(store.load(index.connectionId))
    store.delete(index.connectionId)
    assertTrue(store.connectionIds().isEmpty())
  }

  fun `test the index of a SQLite database finds a table when the connection is closed`() {
    val file = Files.createTempFile("restudio-search", ".db")
    val config = ConnectionConfig().apply { name = "shop"; kind = DataKind.SQLITE; this.file = file.toString() }
    this.config = config
    DataConnections.getInstance().save(config)
    config.kind.adapter().connect(config, null).use { session ->
      session.execute("CREATE TABLE orders (id INTEGER PRIMARY KEY, total REAL)")
      session.execute("CREATE TABLE order_items (id INTEGER PRIMARY KEY, order_id INTEGER)")
      session.execute("CREATE TABLE customers (id INTEGER PRIMARY KEY)")
      session.execute("CREATE VIEW big_orders AS SELECT * FROM orders WHERE total > 100")
      IndexScenario.check(session, mapOf("orders" to NodeKind.TABLE, "big_orders" to NodeKind.VIEW))
    }

    val search = DataSearchIndex.getInstance()
    val job = search.rebuild(project, config.id)!!
    waitFor { job.isCompleted }
    val index = search.index(config.id)!!
    assertEquals(listOf("big_orders", "customers", "order_items", "orders"), index.objects.map { it.searchName }.sorted())
    assertFalse(index.truncated)
    // The index is on the disk too.
    assertEquals(index, search.store.load(config.id))

    // The search does not need the connection.
    runBlocking { DataSessions.getInstance(project).disconnect(config.id) }
    assertFalse(DataSessions.getInstance(project).isConnected(config.id))
    val contributor = DataSearchContributor(project)
    Disposer.register(testRootDisposable, contributor)
    val found = ArrayList<FoundItemDescriptor<DataSearchIndex.Match>>()
    contributor.fetchWeightedElements("ord", EmptyProgressIndicator()) { found.add(it) }
    assertEquals(listOf("orders", "order_items", "big_orders"), found.map { it.item.item.searchName })
    assertFalse(DataSessions.getInstance(project).isConnected(config.id))

    // A result opens the data editor of the table, and the tree selects the table.
    val orders = found.first().item
    DataObjectNavigation.navigate(project, config.id, orders.item)
    waitFor { FileEditorManager.getInstance(project).openFiles.any { it is TableDataFile } }
    val opened = FileEditorManager.getInstance(project).openFiles.filterIsInstance<TableDataFile>().single()
    assertEquals(orders.item.node.path, opened.node.path)

    val explorer = DataExplorer(project)
    Disposer.register(testRootDisposable, explorer)
    explorer.reveal(config.id, orders.item.trail + orders.item.node)
    waitFor { ((explorer.tree.selectionPath?.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? NodeItem)?.node?.name == "orders" }
    assertEquals(listOf("shop", "tables", "orders"), explorer.tree.selectionPath!!.path.drop(1).map {
      when (val item = (it as DefaultMutableTreeNode).userObject) {
        is NodeItem -> item.node.name
        else -> config.name
      }
    })

    // A removed connection loses its index file.
    DataConnections.getInstance().remove(config.id)
    this.config = null
    waitFor { search.store.load(config.id) == null }
    assertNull(search.index(config.id))
  }

  private fun waitFor(condition: () -> Boolean) {
    val end = System.currentTimeMillis() + 20_000
    while (!condition()) {
      check(System.currentTimeMillis() < end) { "The condition did not become true in 20 seconds" }
      PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
      Thread.sleep(20)
    }
  }
}
