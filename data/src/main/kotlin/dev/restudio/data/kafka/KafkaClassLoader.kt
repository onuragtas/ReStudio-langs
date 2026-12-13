package dev.restudio.data.kafka

import org.apache.kafka.clients.CommonClientConfigs

/** Creates the Kafka clients with the class loader that has the Kafka classes. */
internal object KafkaClassLoader {
  /**
   * Runs [block] with the class loader of the Kafka client as the context class loader of the thread. Kafka finds the
   * classes of its settings by name in the context class loader. In the IDE, that loader does not see the plugin classes.
   */
  fun <T> use(block: () -> T): T {
    val thread = Thread.currentThread()
    val before = thread.contextClassLoader
    thread.contextClassLoader = CommonClientConfigs::class.java.classLoader
    try {
      return block()
    }
    finally {
      thread.contextClassLoader = before
    }
  }
}
