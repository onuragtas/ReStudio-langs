package dev.restudio.data.ui

import com.intellij.driver.sdk.ui.ui
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * Kafka and the legacy MongoDB driver load classes in their own way, so they can fail only in the IDE. The tests run
 * only with `-Prestudio.data.docker=true`.
 */
class SourcesUiTest {
  @Test
  fun kafkaShowsTopics() {
    assumeTrue(UiTestIde.docker, "Docker is off")
    val name = "restudio-ui-kafka"
    val port = Docker.freePort()
    Docker.cleanup(name) {
      Docker.run("run", "-d", "--name", name, "-p", "127.0.0.1:$port:$port",
                 "-e", "KAFKA_NODE_ID=1", "-e", "KAFKA_PROCESS_ROLES=broker,controller",
                 "-e", "KAFKA_LISTENERS=PLAINTEXT://:$port,CONTROLLER://:9093",
                 "-e", "KAFKA_ADVERTISED_LISTENERS=PLAINTEXT://localhost:$port",
                 "-e", "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT",
                 "-e", "KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER", "-e", "KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:9093",
                 "-e", "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1", "apache/kafka:4.4.0")
      Docker.retry {
        Docker.run("exec", name, "/opt/kafka/bin/kafka-topics.sh", "--bootstrap-server", "localhost:$port", "--create", "--if-not-exists", "--topic", "uitopic")
      }
      val kafka = SeedConnection("ui-kafka", "bus", "KAFKA", host = "localhost", port = port)
      UiTestIde.run("kafkaShowsTopics", UiTestIde.newProject("kafka"), listOf(kafka)) {
        openDatabases().open("bus", "topics", "uitopic")
      }
    }
  }

  @Test
  fun legacyMongoDriverOpensCollection() {
    assumeTrue(UiTestIde.docker, "Docker is off")
    val name = "restudio-ui-mongo36"
    val port = Docker.freePort()
    Docker.cleanup(name) {
      Docker.run("run", "-d", "--name", name, "-p", "127.0.0.1:$port:27017", "mongo:3.6")
      Docker.retry { Docker.run("exec", name, "mongo", "--quiet", "shop", "--eval", "db.users.save({_id: 1, name: 'ada'}); db.users.save({_id: 2, name: 'bob'})") }
      val mongo = SeedConnection("ui-mongo", "old", "MONGODB", host = "127.0.0.1", port = port, mongoDriver = "LEGACY")
      UiTestIde.run("legacyMongoDriverOpensCollection", UiTestIde.newProject("mongo36"), listOf(mongo)) {
        val tree = openDatabases()
        tree.open("old", "shop", "users")
        tree.doubleClickPath("old", "shop", "users", fullMatch = false)
        waitRows(ui.editorTable(), 2)
      }
    }
  }
}
