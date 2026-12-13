package dev.restudio.data

import com.intellij.openapi.util.JDOMUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.xmlb.XmlSerializer
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.ConnectionType
import dev.restudio.data.model.DataKind
import dev.restudio.data.schema.SchemaObjects
import dev.restudio.data.model.WriteDecision
import dev.restudio.data.model.WriteGuard
import dev.restudio.data.model.effectiveColor
import dev.restudio.data.ui.ObjectFilter
import dev.restudio.data.ui.TreeFilter

/** The connection types, the write check, the groups and the tree filter, without a server. */
class ConnectionSafetyTest : BasePlatformTestCase() {
  fun `test a saved connection of an older version gets the defaults`() {
    // The settings of an older version: the same XML without the new options.
    val saved = ConnectionConfig().apply {
      id = "a1"; name = "shop"; kind = DataKind.MYSQL; connectionType = ConnectionType.PROD; color = "#123456"; group = "g"; confirmWrites = true; readOnly = true
    }
    val old = XmlSerializer.serialize(saved)
    val newOptions = setOf("connectionType", "color", "group", "confirmWrites", "readOnly")
    old.children.toList().filter { it.getAttributeValue("name") in newOptions }.forEach { old.removeContent(it) }
    assertTrue(JDOMUtil.write(old), old.children.none { it.getAttributeValue("name") in newOptions })
    val config = XmlSerializer.deserialize(old, ConnectionConfig::class.java)
    assertEquals("shop", config.name)
    assertEquals(DataKind.MYSQL, config.kind)
    assertEquals(ConnectionType.NONE, config.connectionType)
    assertEquals("", config.color)
    assertEquals("", config.group)
    assertFalse(config.confirmWrites)
    assertFalse(config.readOnly)
    assertEquals("", config.effectiveColor)
    assertEquals(WriteDecision.ALLOW, WriteGuard.decide(config, "sql", "DROP TABLE orders"))
  }

  fun `test the new fields survive the settings and the copy`() {
    val config = ConnectionConfig().apply {
      name = "live"; connectionType = ConnectionType.PROD; color = "#112233"; group = "Payments"; confirmWrites = true; readOnly = true
    }
    val back = XmlSerializer.deserialize(XmlSerializer.serialize(config), ConnectionConfig::class.java)
    for (copy in listOf(back, config.copy())) {
      assertEquals(ConnectionType.PROD, copy.connectionType)
      assertEquals("#112233", copy.color)
      assertEquals("Payments", copy.group)
      assertTrue(copy.confirmWrites)
      assertTrue(copy.readOnly)
    }
  }

  fun `test the color of a type is the default color`() {
    val config = ConnectionConfig().apply { connectionType = ConnectionType.PROD }
    assertEquals(ConnectionType.PROD.defaultColor, config.effectiveColor)
    config.color = "#00FF00"
    assertEquals("#00FF00", config.effectiveColor)
    assertTrue(ConnectionType.PROD.defaultConfirmWrites)
    assertFalse(ConnectionType.DEV.defaultConfirmWrites)
  }

  fun `test the write check of each console`() {
    fun write(extension: String, text: String) = WriteGuard.isWrite(extension, text)
    assertFalse(write("sql", "SELECT * FROM orders WHERE note = 'drop table x'"))
    assertFalse(write("sql", "-- delete everything\nSELECT \"update\" FROM t"))
    assertFalse(write("sql", "with x as (select 1) select * from x"))
    assertFalse(write("sql", "  "))
    assertTrue(write("sql", "DELETE FROM orders"))
    assertTrue(write("sql", "/* a comment */ create table t (id int)"))
    assertTrue(write("sql", "SELECT 1; UPDATE t SET a = 1"))
    assertTrue(write("sql", "SELECT * INTO copy FROM orders"))
    assertTrue(write("sql", "WITH gone AS (DELETE FROM t RETURNING *) SELECT * FROM gone"))
    assertFalse(write("redis", "GET user:1\nHGETALL user:1:profile"))
    assertTrue(write("redis", "GET a\nDEL a"))
    assertTrue(write("redis", "FLUSHDB"))
    assertFalse(write("js", "db.orders.find({status: 'paid'})"))
    assertTrue(write("js", "db.orders.updateOne({_id: 1}, {\$set: {a: 1}})"))
    assertTrue(write("js", "db.orders.aggregate([{\$out: 'copy'}])"))
    assertFalse(write("es", "GET /orders/_search\n{}"))
    assertFalse(write("es", "POST /orders/_search\n{}"))
    assertTrue(write("es", "DELETE /orders"))
    assertTrue(write("es", "POST /orders/_doc\n{}"))
    assertFalse(write("kafka", "consume orders --from-beginning"))
    assertTrue(write("kafka", "produce orders hello"))
  }

  fun `test the decision follows the connection`() {
    val plain = ConnectionConfig()
    val prod = ConnectionConfig().apply { connectionType = ConnectionType.PROD; confirmWrites = true }
    val readOnly = ConnectionConfig().apply { readOnly = true; confirmWrites = true }
    assertEquals(WriteDecision.ALLOW, WriteGuard.decide(plain, write = true))
    assertEquals(WriteDecision.ALLOW, WriteGuard.decide(null, write = true))
    assertEquals(WriteDecision.CONFIRM, WriteGuard.decide(prod, write = true))
    assertEquals(WriteDecision.ALLOW, WriteGuard.decide(prod, write = false))
    assertEquals(WriteDecision.DENY, WriteGuard.decide(readOnly, write = true))
    assertEquals(WriteDecision.CONFIRM, WriteGuard.decide(prod, "sql", "ALTER TABLE t ADD c INT"))
    assertEquals(WriteDecision.ALLOW, WriteGuard.decide(prod, "sql", "SELECT 1"))
    assertEquals(WriteDecision.DENY, WriteGuard.decide(readOnly, "redis", "SET a 1"))
  }

  fun `test the groups of the tree`() {
    fun config(name: String, group: String) = ConnectionConfig().apply { this.name = name; this.group = group }
    val groups = TreeFilter.groups(listOf(config("b", ""), config("x", "Prod "), config("a", ""), config("y", "dev"), config("w", "Prod")))
    assertEquals(listOf("", "dev", "Prod"), groups.map { it.first })
    assertEquals(listOf(listOf("a", "b"), listOf("y"), listOf("w", "x")), groups.map { (_, list) -> list.map { it.name } })
    assertEquals(listOf("" to emptyList<ConnectionConfig>()), TreeFilter.groups(emptyList()))
  }

  fun `test the filter hides kinds of objects`() {
    val filter = TreeFilter(setOf(ObjectFilter.VIEWS, ObjectFilter.COLUMNS))
    val viewsFolder = DataNode(NodeKind.FOLDER, "views", mapOf(JdbcSession.TYPE to "VIEW"))
    val tablesFolder = DataNode(NodeKind.FOLDER, "tables", mapOf(JdbcSession.TYPE to "TABLE"))
    val table = DataNode(NodeKind.TABLE, "orders")
    assertFalse(filter.accepts(DataKind.POSTGRESQL, viewsFolder))
    assertTrue(filter.accepts(DataKind.POSTGRESQL, tablesFolder))
    assertTrue(filter.accepts(DataKind.POSTGRESQL, table))
    assertFalse(filter.accepts(DataKind.POSTGRESQL, DataNode(NodeKind.VIEW, "v")))
    assertFalse(filter.accepts(DataKind.POSTGRESQL, DataNode(NodeKind.COLUMN, "id", leaf = true)))
    assertTrue(filter.accepts(DataKind.POSTGRESQL, DataNode(NodeKind.SCHEMA, "public")))
    // A SQL table keeps its keys and indexes folders; the columns folder goes away.
    assertTrue(filter.canExpand(DataKind.POSTGRESQL, table))
    assertFalse(filter.canExpand(DataKind.CASSANDRA, table))
    val tablePath = mapOf(JdbcSession.TYPE to "TABLE", JdbcSession.TABLE to "orders")
    assertFalse(filter.accepts(DataKind.POSTGRESQL, DataNode(NodeKind.FOLDER, "columns", tablePath + (SchemaObjects.TABLE_FOLDER to SchemaObjects.COLUMNS))))
    assertTrue(filter.accepts(DataKind.POSTGRESQL, DataNode(NodeKind.FOLDER, "keys", tablePath + (SchemaObjects.TABLE_FOLDER to SchemaObjects.KEYS))))
    assertTrue(filter.canExpand(DataKind.POSTGRESQL, tablesFolder))
    // A Redis key is not a column, and a Redis connection uses the key pattern instead.
    assertTrue(filter.accepts(DataKind.REDIS, DataNode(NodeKind.KEY, "a", leaf = true)))
    filter.redisPatterns["r1"] = "user:*"
    assertEquals("user:*", filter.pattern("r1"))
    assertEquals("", filter.pattern("r2"))
  }

  fun `test the filter text keeps the connections with found objects or a matching name`() {
    val shop = ConnectionConfig().apply { id = "1"; name = "Shop" }
    val cache = ConnectionConfig().apply { id = "2"; name = "cache"; group = "Prod" }
    val other = ConnectionConfig().apply { id = "3"; name = "other" }
    val item = dev.restudio.data.search.IndexedObject(DataNode(NodeKind.TABLE, "orders"), emptyList())
    val result = TreeFilter.filtered("prod", listOf(shop, cache, other), mapOf(shop.id to listOf(item)))
    assertEquals(listOf("Shop", "cache"), result.map { it.config.name })
    assertEquals(listOf(item), result[0].objects)
    assertEquals(emptyList<Any>(), result[1].objects)
    assertEquals("*user:*", TreeFilter.redisGlob("user:"))
    assertEquals("*a\\*b\\?*", TreeFilter.redisGlob("a*b?"))
  }

  fun `test the dialog opens the Environment section only for a value that is not the default`() {
    assertFalse(ConnectionConfig().hasEnvironment)
    val changes = listOf<ConnectionConfig.() -> Unit>(
      { connectionType = ConnectionType.PROD }, { color = "#FF0000" }, { group = "Prod" }, { confirmWrites = true }, { readOnly = true },
      { aiAccess = dev.restudio.data.ai.AiAccess.SAMPLE_ROWS },
    )
    changes.forEachIndexed { i, change -> assertTrue("change $i", ConnectionConfig().apply(change).hasEnvironment) }
  }
}
