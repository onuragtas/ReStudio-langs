package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.jdbc.JdbcDialect
import dev.restudio.data.jdbc.JdbcTarget
import dev.restudio.data.jdbc.NativeUrls
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.TlsMode
import dev.restudio.data.redis.RedisTarget
import redis.clients.jedis.HostAndPort

/** The node lists and the URL parsing, without a server. */
class ConnectionUrlTest : BasePlatformTestCase() {
  fun `test parses a node list`() {
    assertEquals(listOf("a" to 7000, "b" to 7001, "c" to 6379, "::1" to 6380, "::1" to 6379),
                 ConnectionConfig.parseEndpoints(" a:7000, b:7001,c ,[::1]:6380, ::1", 6379))
  }

  fun `test hides the password in the location`() {
    val config = ConnectionConfig().apply { kind = DataKind.MONGODB; url = "mongodb://root:s3cret@h1,h2/?replicaSet=rs0" }
    assertEquals("mongodb://root:***@h1,h2/?replicaSet=rs0", config.location())
    val cluster = ConnectionConfig().apply { kind = DataKind.REDIS; host = "a:7000,b:7001" }
    assertEquals("a:7000,b:7001", cluster.location())
    val sqlite = ConnectionConfig().apply { kind = DataKind.SQLITE; url = "jdbc:sqlite:x"; file = "/tmp/x.db" }
    assertFalse(sqlite.usesUrl)
  }

  fun `test parses a redis url`() {
    val target = RedisTarget.parse("rediss://app:p%40ss@cache.example.com:6380/2", null, null, TlsMode.DISABLE)
    assertEquals(listOf(HostAndPort("cache.example.com", 6380)), target.nodes)
    assertEquals("app", target.user)
    assertEquals("p@ss", target.password)
    assertEquals(2, target.database)
    assertEquals(TlsMode.VERIFY, target.tlsMode)
    assertNull(target.master)
  }

  fun `test parses a sentinel url`() {
    val target = RedisTarget.parse("redis-sentinel://s1,s2:26380/1#main", null, "typed", TlsMode.DISABLE)
    assertEquals(listOf(HostAndPort("s1", 26379), HostAndPort("s2", 26380)), target.nodes)
    assertEquals("typed", target.password)
    assertEquals(1, target.database)
    assertEquals("main", target.master)
    assertEquals(TlsMode.DISABLE, target.tlsMode)
  }

  fun `test rejects a wrong redis url`() {
    assertTrue(runCatching { RedisTarget.parse("http://x", null, null, TlsMode.DISABLE) }.isFailure)
    assertTrue(runCatching { RedisTarget.parse("redis://x/abc", null, null, TlsMode.DISABLE) }.isFailure)
  }

  fun `test changes a native URL to a JDBC URL`() {
    assertEquals(JdbcTarget("jdbc:postgresql://127.0.0.1:5432/olr", "olr", "p@ss:w"),
                 NativeUrls.toJdbc("postgresql://olr:p%40ss:w@127.0.0.1:5432/olr", JdbcDialect.POSTGRESQL))
    assertEquals(JdbcTarget("jdbc:postgresql://h1:5432,h2:5433/shop?sslmode=require", "app", null),
                 NativeUrls.toJdbc("postgres://app@h1:5432,h2:5433/shop?sslmode=require", JdbcDialect.POSTGRESQL))
    assertEquals(JdbcTarget("jdbc:mariadb://db/sales", "root", "pw"), NativeUrls.toJdbc("mysql://root:pw@db/sales", JdbcDialect.MYSQL))
    // A JDBC URL stays as it is.
    val jdbc = "jdbc:postgresql://h/db?user=a"
    assertEquals(JdbcTarget(jdbc, null, null), NativeUrls.toJdbc(jdbc, JdbcDialect.POSTGRESQL))
    val config = ConnectionConfig().apply { kind = DataKind.POSTGRESQL; url = "postgresql://olr:change@h/olr" }
    assertTrue(config.usesUrl)
    assertEquals("postgresql://olr:***@h/olr", config.location())
  }

  fun `test the tree hides the password of each URL form`() {
    fun hidden(url: String) = ConnectionConfig.hidePassword(url)
    assertEquals("jdbc:sqlserver://h:1433;user=sa;password=***;encrypt=false", hidden("jdbc:sqlserver://h:1433;user=sa;password=p@ss;encrypt=false"))
    assertEquals("jdbc:sqlserver://h;Password=***;user=sa", hidden("jdbc:sqlserver://h;Password={a;b}}c};user=sa"))
    assertEquals("jdbc:sqlserver://h;password=***", hidden("jdbc:sqlserver://h;password=a&b"))
    assertEquals("jdbc:postgresql://h/shop?user=app&password=***", hidden("jdbc:postgresql://h/shop?user=app&password=secret"))
    assertEquals("jdbc:oracle:thin:shop/***@//h:1521/XE", hidden("jdbc:oracle:thin:shop/secret@//h:1521/XE"))
    assertEquals("jdbc:oracle:thin:@//h:1521/XE", hidden("jdbc:oracle:thin:@//h:1521/XE"))
    assertEquals("jdbc:mysql://h/shop?sslMode=trust", hidden("jdbc:mysql://h/shop?sslMode=trust"))
  }
}
