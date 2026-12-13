package dev.restudio.data

import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.jdbc.JdbcSession
import dev.restudio.data.redis.RedisSession
import dev.restudio.data.ui.TreeTarget
import junit.framework.TestCase

class TreeTargetTest : TestCase() {
  private fun node(kind: NodeKind, name: String, vararg path: Pair<String, String>) = DataNode(kind, name, mapOf(*path))

  fun `test a table opened through a foreign key`() {
    val schema = JdbcSession.SCHEMA to "public"
    val target = TreeTarget(node(NodeKind.TABLE, "orders", JdbcSession.CATALOG to "shop", schema, JdbcSession.TABLE to "orders"))
    assertTrue(target.isBelow(node(NodeKind.SCHEMA, "public", schema)))
    assertFalse(target.isBelow(node(NodeKind.SCHEMA, "audit", JdbcSession.SCHEMA to "audit")))
    assertTrue(target.isBelow(node(NodeKind.FOLDER, "tables", schema, JdbcSession.TYPE to "TABLE")))
    assertFalse(target.isBelow(node(NodeKind.FOLDER, "views", schema, JdbcSession.TYPE to "VIEW")))
    assertFalse(target.isBelow(node(NodeKind.FOLDER, "indexes", schema, JdbcSession.TYPE to "INDEX")))
    val row = node(NodeKind.TABLE, "orders", schema, JdbcSession.TYPE to "TABLE", JdbcSession.TABLE to "orders")
    assertTrue(target.isAt(row))
    assertFalse(target.isBelow(row))
    assertFalse(target.isAt(node(NodeKind.TABLE, "items", schema, JdbcSession.TYPE to "TABLE", JdbcSession.TABLE to "items")))
  }

  fun `test a redis key in its database and its groups`() {
    fun key(vararg path: Pair<String, String>) = TreeTarget(node(NodeKind.KEY, "app:user:1", RedisSession.KEY to "app:user:1", *path))
    val first = node(NodeKind.DATABASE, "db0", RedisSession.DB to "0", RedisSession.DEFAULT to "true")
    val third = node(NodeKind.DATABASE, "db3", RedisSession.DB to "3")
    assertTrue(key().isBelow(first))
    assertFalse(key().isBelow(third))
    assertFalse(key(RedisSession.DB to "3").isBelow(first))
    assertTrue(key(RedisSession.DB to "3").isBelow(third))
    assertTrue(key().isBelow(node(NodeKind.FOLDER, "user", RedisSession.PREFIX to "app:user:")))
    assertFalse(key().isBelow(node(NodeKind.FOLDER, "use", RedisSession.PREFIX to "app:use:")))
    assertTrue(key().isAt(node(NodeKind.KEY, "1", RedisSession.KEY to "app:user:1", "type" to "hash")))
    assertFalse(key().isAt(node(NodeKind.KEY, "1", RedisSession.KEY to "app:user:1", "type" to "hash", RedisSession.DB to "3")))
  }
}
