package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.DockerSupport.cleanup
import dev.restudio.data.DockerSupport.docker
import dev.restudio.data.DockerSupport.freePort
import dev.restudio.data.DockerSupport.retry
import dev.restudio.data.DockerSupport.waitForPort
import dev.restudio.data.discover.ConnectionScanner

/** The connections that the scan finds in code open on real servers. It runs only with `-Prestudio.data.docker=true`. */
class DockerDiscoveryTest : BasePlatformTestCase() {
  /** The user is only in the database of the URL, so a login against "admin" fails. */
  fun `test MongoDB user of the URL database`() {
    if (!DockerSupport.enabled) return
    for (image in listOf("mongo:7", "mongo:3.6")) {
      val name = "restudio-data-discover-mongo"
      val port = freePort()
      cleanup(listOf(name)) {
        docker("run", "-d", "--name", name, "-p", "127.0.0.1:$port:27017",
               "-e", "MONGO_INITDB_ROOT_USERNAME=root", "-e", "MONGO_INITDB_ROOT_PASSWORD=secret", image)
        waitForPort(port)
        retry {
          docker("exec", name, if (image == "mongo:7") "mongosh" else "mongo", "-u", "root", "-p", "secret", "--authenticationDatabase", "admin", "shop",
                 "--eval", "db.createUser({user: 'app', pwd: 'p@w', roles: ['readWrite']})")
        }
        open("<?php if(!defined('MONGO_HOST')) define('MONGO_HOST','mongodb://app:p%40w@127.0.0.1:$port/shop');", "a.php")
      }
    }
  }

  fun `test PostgreSQL and Redis`() {
    if (!DockerSupport.enabled) return
    val names = listOf("restudio-data-discover-pg", "restudio-data-discover-redis")
    val (pg, redis) = freePort() to freePort()
    cleanup(names) {
      docker("run", "-d", "--name", names[0], "-p", "127.0.0.1:$pg:5432", "-e", "POSTGRES_USER=app", "-e", "POSTGRES_PASSWORD=p@w", "-e", "POSTGRES_DB=shop", "postgres:17-alpine")
      docker("run", "-d", "--name", names[1], "-p", "127.0.0.1:$redis:6379", "redis:7-alpine", "redis-server", "--requirepass", "p@w")
      waitForPort(pg)
      waitForPort(redis)
      open("conn = psycopg2.connect(host='127.0.0.1', port=$pg, user='app', password='p@w', dbname='shop')", "a.py")
      open("dsn := \"postgres://app:p%40w@127.0.0.1:$pg/shop?sslmode=disable\"", "a.go")
      open("rdb := redis.NewClient(&redis.Options{Addr: \"127.0.0.1:$redis\", Password: \"p@w\", DB: 1})", "b.go")
    }
  }

  private fun open(code: String, file: String) {
    val found = ConnectionScanner.scan(file, code).single()
    assertFalse("p@w" in found.config.url || "p%40w" in found.config.url)
    retry { found.config.kind.adapter().connect(found.config, found.password) }.use { it.children(null) }
    assertTrue(runCatching { found.config.kind.adapter().connect(found.config, "wrong").use { it.children(null) } }.isFailure)
  }
}
