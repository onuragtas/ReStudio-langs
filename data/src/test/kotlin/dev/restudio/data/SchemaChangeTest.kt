package dev.restudio.data

import dev.restudio.data.console.SchemaChange
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SchemaChangeTest {
  @Test
  fun useAndInsertChangeTheNamesButNotTheTree() {
    for (text in listOf("use shop", "USE shop;", "  use shop", "db.users.insertOne({a: 1})", "db.users.insertMany([{a: 1}])")) {
      assertTrue(text, SchemaChange.changesNames(text))
      assertFalse(text, SchemaChange.changesTree(text))
    }
  }

  @Test
  fun ddlChangesTheTreeAndTheNames() {
    for (text in listOf("CREATE TABLE a (id int)", "alter table a add b int", "drop table a", "db.users.drop()", "db.users.createIndex({a: 1})")) {
      assertTrue(text, SchemaChange.changesTree(text))
      assertTrue(text, SchemaChange.changesNames(text))
    }
  }

  @Test
  fun readsChangeNothing() {
    for (text in listOf("select * from users", "db.users.find({})")) {
      assertFalse(text, SchemaChange.changesNames(text))
      assertFalse(text, SchemaChange.changesTree(text))
    }
  }
}
