package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.treeStructure.Tree
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.schema.DdlGenerator
import dev.restudio.data.ui.TreeBulk
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

class TreeBulkTest : BasePlatformTestCase() {
  fun `test a selected parent covers the selected rows below it`() {
    val root = DefaultMutableTreeNode("root")
    val rows = listOf("a", "b", "c").map { DefaultMutableTreeNode(it).also(root::add) }
    val child = DefaultMutableTreeNode("a1").also(rows[0]::add)
    val tree = Tree(root).apply { expandPath(TreePath(rows[0].path)) }
    tree.selectionPaths = arrayOf(TreePath(rows[2].path), TreePath(child.path), TreePath(rows[0].path))
    assertEquals(listOf("a", "c"), TreeBulk.topRows(tree).map { it.userObject })
    tree.selectionPaths = arrayOf(TreePath(rows[1].path), TreePath(child.path))
    assertEquals(listOf("a1", "b"), TreeBulk.topRows(tree).map { it.userObject })
  }

  fun `test an item runs again after the item that it needs`() {
    val gone = mutableListOf<String>()
    val needs = mapOf("customers" to "orders", "orders" to "items")
    fun drop(name: String) {
      check(needs[name].let { it == null || it in gone }) { "$name is in use" }
      gone += name
    }
    assertTrue(TreeBulk.run(listOf("customers", "orders", "items"), ::drop).failed.isEmpty())
    assertEquals(listOf("items", "orders", "customers"), gone)
    gone.clear()
    val result = TreeBulk.run(listOf("customers", "log"), ::drop)
    assertEquals(1, result.done)
    assertEquals(listOf("customers" to "customers is in use"), result.failed.map { it.first to it.second.message })
  }

  fun `test a long list ends with the count of the rest`() {
    assertEquals("1\n2", TreeBulk.list(listOf("1", "2")))
    val lines = TreeBulk.list((1..25).map { "$it" }).lines()
    assertEquals(11, lines.size)
    assertTrue(lines.last(), "15" in lines.last())
  }

  fun `test PostgreSQL truncates all the tables in one statement`() {
    val tables = listOf("s" to "a", "s" to "b")
    assertEquals(1, DdlGenerator(JdbcDialect.POSTGRESQL).truncate(tables).size)
    assertEquals(2, DdlGenerator(JdbcDialect.MYSQL).truncate(tables).size)
  }
}
