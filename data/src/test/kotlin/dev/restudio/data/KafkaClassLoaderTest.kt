package dev.restudio.data

import dev.restudio.data.kafka.KafkaAdapter
import dev.restudio.data.kafka.KafkaClassLoader
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import org.apache.kafka.clients.admin.Admin
import org.junit.Assert.assertSame
import org.junit.Test
import java.time.Duration

/** In the IDE, the context class loader of a thread does not see the classes of the plugin. */
class KafkaClassLoaderTest {
  @Test
  fun clientStartsWhenTheContextClassLoaderDoesNotSeeKafka() {
    val thread = Thread.currentThread()
    val before = thread.contextClassLoader
    val foreign = ClassLoader.getPlatformClassLoader()
    thread.contextClassLoader = foreign
    try {
      val config = ConnectionConfig().apply { kind = DataKind.KAFKA; host = "127.0.0.1"; port = 1 }
      KafkaClassLoader.use {
        assertSame(Admin::class.java.classLoader, thread.contextClassLoader)
        Admin.create(KafkaAdapter.properties(config, null))
      }.close(Duration.ZERO)
      assertSame(foreign, thread.contextClassLoader)
    }
    finally {
      thread.contextClassLoader = before
    }
  }
}
