package dev.restudio.data.transfer

import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataSession
import dev.restudio.data.redis.RedisSession
import dev.restudio.data.redis.inDatabase
import dev.restudio.data.redis.redis

/**
 * Copies Redis keys to another database or server with `DUMP` and `RESTORE`. The key keeps its type, its value and its
 * TTL. The calls block, so do not call them on the EDT.
 */
class RedisTransfer(source: DataSession, target: DataSession, private val spec: TransferSpec) {
  private val source = source.inDatabase(spec.sourcePath[RedisSession.DB]?.toIntOrNull())
  private val target = target.inDatabase(spec.targetPath[RedisSession.DB]?.toIntOrNull())

  /** The keys of the transfer: the keys of [TransferSpec.objects], or the keys that match the pattern. */
  fun keys(): List<String> = spec.objects.ifEmpty {
    val redis = source.redis() ?: error(DataBundle.message("transfer.error.redis"))
    redis.scanKeys(spec.pattern.ifEmpty { "*" }, MAX_KEYS)
  }

  fun run(monitor: TransferMonitor): TransferSummary {
    val keys = keys()
    val rename = spec.newName.takeIf { it.isNotEmpty() && keys.size == 1 }
    monitor.item(spec.pattern.ifEmpty { keys.singleOrNull() ?: DataBundle.message("transfer.redis.keys", keys.size) }, 0, 1)
    var copied = 0L
    var skipped = 0L
    val errors = mutableListOf<String>()
    var cancelled = false
    for ((index, key) in keys.withIndex()) {
      if (monitor.cancelled) {
        cancelled = true
        break
      }
      try {
        when (copy(key, rename ?: key)) {
          true -> copied++
          false -> skipped++
        }
      }
      catch (e: Exception) {
        errors += "$key: ${SqlTransfer.message(e)}"
      }
      if (index % PROGRESS_STEP == 0) monitor.rows(index.toLong(), keys.size.toLong())
    }
    monitor.rows(keys.size.toLong(), keys.size.toLong())
    val error = errors.takeIf { it.isNotEmpty() }?.let { DataBundle.message("transfer.redis.errors", it.size, it.take(MAX_ERRORS).joinToString("\n")) }
    val name = spec.pattern.ifEmpty { DataBundle.message("transfer.redis.keys", keys.size) }
    return TransferSummary(listOf(TransferItem(name, copied, error, skipped)), cancelled)
  }

  /** Copies one key. Gives false when the key does not exist any more, or the target has it and the copy must not replace it. */
  private fun copy(key: String, newKey: String): Boolean {
    val dump = source.command(listOf("DUMP", key)) as? ByteArray ?: return false
    val ttl = (source.command(listOf("PTTL", key)) as? Long ?: -1L).coerceAtLeast(0L)
    val args = mutableListOf<Any>("RESTORE", newKey, ttl.toString(), dump)
    if (spec.replace) args += "REPLACE"
    try {
      target.command(args)
    }
    catch (e: Exception) {
      if (e.message?.contains("BUSYKEY") == true) return false
      throw e
    }
    if (spec.move) source.command(listOf("DEL", key))
    return true
  }

  companion object {
    /** At most this many keys of a pattern go into one transfer. */
    const val MAX_KEYS = 1_000_000
    private const val PROGRESS_STEP = 100
    private const val MAX_ERRORS = 5
  }
}
