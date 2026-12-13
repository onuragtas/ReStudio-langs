package dev.restudio.data

import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.MongoDriver
import dev.restudio.data.mongo.LegacyMongoSession
import dev.restudio.data.mongo.MongoDriverChoice
import org.bson.BsonDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MongoDriverChoiceTest {
  @Test
  fun `the wire version error selects the legacy driver`() {
    val error = RuntimeException("Server at localhost:27017 reports wire version 6, but this version of the driver requires at least 8 (MongoDB 4.2).")
    assertTrue(MongoDriverChoice.needsLegacy(error))
    assertTrue(MongoDriverChoice.needsLegacy(IllegalStateException("connect failed", error)))
  }

  @Test
  fun `the incompatible driver exception selects the legacy driver`() {
    val cluster = com.mongodb.connection.ClusterDescription(com.mongodb.connection.ClusterConnectionMode.SINGLE, com.mongodb.connection.ClusterType.UNKNOWN, emptyList())
    val incompatible = com.mongodb.MongoIncompatibleDriverException("incompatible", cluster)
    assertTrue(MongoDriverChoice.needsLegacy(incompatible))
  }

  @Test
  fun `other errors keep the modern driver`() {
    assertFalse(MongoDriverChoice.needsLegacy(RuntimeException("Exception authenticating MongoCredential")))
    assertFalse(MongoDriverChoice.needsLegacy(RuntimeException("Timed out after 10000 ms while waiting to connect.")))
    assertFalse(MongoDriverChoice.needsLegacy(RuntimeException()))
  }

  @Test
  fun `a new connection uses the automatic choice and a copy keeps the driver`() {
    assertEquals(MongoDriver.AUTO, ConnectionConfig().mongoDriver)
    val config = ConnectionConfig().apply { mongoDriver = MongoDriver.LEGACY }
    assertEquals(MongoDriver.LEGACY, config.copy().mongoDriver)
  }

  @Test
  fun `the legacy index name is the name of the driver`() {
    assertEquals("customer_1_total_-1", LegacyMongoSession.indexName(BsonDocument.parse("{customer: 1, total: -1}")))
  }
}
