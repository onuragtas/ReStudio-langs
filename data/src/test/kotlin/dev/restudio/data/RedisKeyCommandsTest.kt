package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.redis.RedisCommandLine
import dev.restudio.data.redis.RedisKeyCommands
import dev.restudio.data.redis.RedisKeyType

class RedisKeyCommandsTest : BasePlatformTestCase() {
  fun `test makes the commands of each type`() {
    assertEquals(listOf("SET a:b \"merhaba dünya\" EX 60"), RedisKeyCommands.create("a:b", RedisKeyType.STRING, "merhaba dünya", 60))
    assertEquals(listOf("HSET u name Ada email a=b@x", "EXPIRE u 5"),
                 RedisKeyCommands.create("u", RedisKeyType.HASH, "name=Ada\n\n email = a=b@x ", 5))
    assertEquals(listOf("RPUSH q 1 \"two words\""), RedisKeyCommands.create("q", RedisKeyType.LIST, "1\ntwo words\n", null))
    assertEquals(listOf("SADD s go php"), RedisKeyCommands.create("s", RedisKeyType.SET, "go\nphp", null))
    assertEquals(listOf("ZADD z 1.5 ada -2 bob"), RedisKeyCommands.create("z", RedisKeyType.ZSET, "ada=1.5\nbob=-2", null))
    assertEquals(listOf("XADD x * level info"), RedisKeyCommands.create("x", RedisKeyType.STREAM, "level=info", null))
    assertEquals("RENAMENX a \"b c\"", RedisKeyCommands.rename("a", "b c"))
    assertEquals("PERSIST a", RedisKeyCommands.ttl("a", null))
    assertEquals("EXPIRE a 9", RedisKeyCommands.ttl("a", 9))
    assertEquals("UNLINK \"it's\"", RedisKeyCommands.delete("it's"))
  }

  fun `test a value with quotes and lines survives the command line`() {
    val value = "line \"one\"\nline 'two' \\ end"
    val command = RedisKeyCommands.create("k", RedisKeyType.STRING, value, null).single()
    assertEquals(listOf("SET", "k", value), RedisCommandLine.parse(command))
  }

  fun `test rejects wrong input`() {
    fun fails(block: () -> Unit) = assertTrue(runCatching(block).isFailure)
    fails { RedisKeyCommands.create("", RedisKeyType.STRING, "x", null) }
    fails { RedisKeyCommands.create("k", RedisKeyType.STRING, "x", 0) }
    fails { RedisKeyCommands.create("k", RedisKeyType.LIST, " \n", null) }
    fails { RedisKeyCommands.create("k", RedisKeyType.HASH, "no-equals", null) }
    fails { RedisKeyCommands.create("k", RedisKeyType.ZSET, "ada=high", null) }
    fails { RedisKeyCommands.rename("k", "") }
  }
}
