package dev.restudio.data.ai

import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.ConnectionType

/**
 * What the AI can see of one connection: in a prompt, and through the MCP server. Each level includes the levels
 * before it. The AI never sees the host, the user, the password or the file of a connection.
 */
enum class AiAccess {
  /** The level of the connection type: [NONE] for a production connection, else [COLUMNS]. */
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

/** The AI access of the connection, with [AiAccess.DEFAULT] replaced by the level of its type. */
val ConnectionConfig.effectiveAiAccess: AiAccess
  get() = when (aiAccess) {
    AiAccess.DEFAULT -> if (connectionType == ConnectionType.PROD) AiAccess.NONE else AiAccess.COLUMNS
    else -> aiAccess
  }
