package dev.restudio.data.ai

import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind

/**
 * What the AI can see of one connection: in a prompt, and through the MCP server. Each level includes the levels
 * before it. The AI never sees the host, the user, the password or the file of a connection.
 */
enum class AiAccess {
  /** The user made no choice. The level is [SAMPLE_ROWS] in all environments. Consul gets [NONE], because its values often have passwords. */
  DEFAULT,

  /** Nothing of the connection. */
  NONE,

  /** The names of the schemas, tables and collections. */
  NAMES,

  /** The names and the columns of the tables. */
  COLUMNS,

  /** The columns and some rows of each table ([ConnectionConfig.aiSampleRows]). Only this level shows row values. */
  SAMPLE_ROWS;

  /** True when this level includes [level]. */
  fun allows(level: AiAccess): Boolean = ordinal >= level.ordinal
}

/** The AI access of the connection, with [AiAccess.DEFAULT] replaced by the default level. */
val ConnectionConfig.effectiveAiAccess: AiAccess
  get() = when {
    aiAccess != AiAccess.DEFAULT -> aiAccess
    kind == DataKind.CONSUL -> AiAccess.NONE
    else -> AiAccess.SAMPLE_ROWS
  }
