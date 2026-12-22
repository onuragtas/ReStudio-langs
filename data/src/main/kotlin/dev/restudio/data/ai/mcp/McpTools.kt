package dev.restudio.data.ai.mcp

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.logger
import dev.restudio.data.ai.AiAccess
import dev.restudio.data.ai.effectiveAiAccess
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.schema.SchemaObjects
import dev.restudio.data.api.QueryResult
import dev.restudio.data.consul.consul
import dev.restudio.data.logs.LogSession
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.ConnectionType
import dev.restudio.data.model.DataConnector
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.WriteDecision
import dev.restudio.data.model.WriteGuard
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** An error that a tool gives to the MCP client as an error result. */
class McpToolError(message: String) : Exception(message)

/**
 * The tools of the MCP server. They use their own sessions, apart from the sessions of the projects. Each tool checks the
 * [AiAccess] of the connection. A connection with [AiAccess.NONE] is not visible.
 *
 * [allowWrites] is the "Allow writes from MCP" setting. A write also needs a connection without write rules: the MCP
 * server cannot ask the user to confirm.
 */
class McpTools(
  private val connections: () -> List<ConnectionConfig>,
  private val allowWrites: () -> Boolean,
  private val password: (ConnectionConfig) -> String?,
  private val sshSecret: (ConnectionConfig) -> String?,
  private val providers: () -> List<McpToolProvider> = McpToolProvider::all,
) : AutoCloseable {
  private val sessions = ConcurrentHashMap<String, DataSession>()
  private val locks = ConcurrentHashMap<String, Any>()

  /** The tool definitions of `tools/list`. */
  fun definitions(): JsonArray = JsonArray().apply {
    add(tool(
      "list_connections",
      "Lists the database connections that the AI can see, with their kinds, environments and access levels. " +
      "The environment \"$UNKNOWN\" means that the user did not set it, so the connection can be a production database. " +
      "\"environment_guess\" is the environment that the name or the host suggests, when the user did not set one. " +
      "\"writes\" tells whether run_query can change data: allowed, off_in_settings, ai_read_only, read_only, confirm, " +
      "unknown_environment or looks_like_production. " +
      "\"hidden\" is the number of connections that the user hides from the AI.",
      props("environment" to string("Gives only the connections of this environment.").apply {
        add("enum", JsonArray().apply { ConnectionType.entries.forEach { add(it.environment) } })
      }),
    ))
    add(tool(
      "list_objects",
      "Lists the objects below a path in the tree of a connection: databases, schemas, tables, collections or keys. " +
      "An empty path gives the top level. Each path item is the name of an object at that level.",
      props("connection" to string("The id or the name of the connection."), "path" to stringArray("The object names from the top level.")),
      "connection",
    ))
    add(tool(
      "describe_table",
      "Gives the columns and the foreign keys of a table or a view.",
      props("connection" to string("The id or the name of the connection."), "table" to string("The table name."), "schema" to string("The schema name, if the database has schemas.")),
      "connection", "table",
    ))
    add(tool(
      "run_query",
      "Runs one statement in the console language of the connection and gives the rows. The tool refuses a change of " +
      "data or schema unless the user allowed writes from MCP and the connection has no write rules.",
      props(
        "connection" to string("The id or the name of the connection."),
        "sql" to string("The statement."),
        "limit" to JsonObject().apply {
          addProperty("type", "integer")
          addProperty("description", "The largest number of rows to give. The default is $DEFAULT_LIMIT, the maximum $MAX_LIMIT.")
        },
        "timeout_seconds" to JsonObject().apply {
          addProperty("type", "integer")
          addProperty("description", "The server stops the statement after this time. The default is the query timeout of the connection, " +
                                     "or $DEFAULT_TIMEOUT seconds. The maximum is $MAX_TIMEOUT.")
        },
        "full_values" to JsonObject().apply {
          addProperty("type", "boolean")
          addProperty("description", "Gives the long values in full. Without it, a value is cut at $MAX_CELL_TEXT characters. Then the maximum limit is $MAX_FULL_ROWS.")
        },
      ),
      "connection", "sql",
    ))
    add(tool(
      "read_key",
      "Reads the value of a key of a Consul connection. Consul has no query language, so run_query does not work there. " +
      "A key with a / at the end is a folder: the tool gives all the values below it, for at most $MAX_KEYS keys. " +
      "A value that is not text comes as base64.",
      props(
        "connection" to string("The id or the name of the connection."),
        "key" to string("The full key, for example team/app/test/appsettings.json. It is the path of list_objects with / between the names."),
      ),
      "connection", "key",
    ))
    McpLogTools.definitions { name, description, properties, required -> tool(name, description, properties, *required) }.forEach(::add)
    McpStoreTools.definitions { name, description, properties, required -> tool(name, description, properties, *required) }.forEach(::add)
    McpGrafanaTools.definitions { name, description, properties, required -> tool(name, description, properties, *required) }.forEach(::add)
    providers().forEach { provider -> provider.definitions().forEach(::add) }
  }

  /** Runs the tool [name] with [arguments]. It gives the JSON result, or throws [McpToolError]. */
  fun call(name: String, arguments: JsonObject): JsonElement = when (name) {
    "list_connections" -> listConnections(arguments.optionalText("environment"))
    "list_objects" -> listObjects(find(arguments.text("connection")), arguments.getAsJsonArray("path")?.map { it.asString }.orEmpty())
    "describe_table" -> describeTable(find(arguments.text("connection")), arguments.text("table"), arguments.optionalText("schema"))
    "run_query" -> runQuery(find(arguments.text("connection")), arguments.text("sql"), arguments.get("limit")?.asInt ?: DEFAULT_LIMIT,
                            arguments.get("timeout_seconds")?.asInt, arguments.get("full_values")?.asBoolean == true)
    "read_key" -> readKey(find(arguments.text("connection")), arguments.text("key"))
    in McpLogTools.ALL -> logs(find(arguments.text("connection")), name, arguments)
    in McpStoreTools.ALL -> stores(find(arguments.text("connection")), name, arguments)
    in McpGrafanaTools.ALL -> grafana(find(arguments.text("connection")), name, arguments)
    else -> providers().firstOrNull { name in it.names }?.call(name, arguments) ?: throw McpToolError("Unknown tool: $name")
  }

  private fun visible(): List<ConnectionConfig> = connections().filter { it.effectiveAiAccess.allows(AiAccess.NAMES) }

  /** The environment name that a client sees. */
  private val ConnectionType.environment: String
    get() = if (this == ConnectionType.NONE) UNKNOWN else name.lowercase()

  private fun listConnections(environment: String?): JsonElement {
    if (environment != null && ConnectionType.entries.none { it.environment == environment }) {
      throw McpToolError("Unknown environment \"$environment\". Use one of: ${ConnectionType.entries.joinToString(", ") { it.environment }}.")
    }
    val visible = visible()
    return JsonObject().apply {
      add("connections", JsonArray().apply {
        for (config in visible.filter { environment == null || it.connectionType.environment == environment }) {
          add(JsonObject().apply {
            addProperty("id", config.id)
            addProperty("name", config.name)
            addProperty("kind", config.kind.displayName)
            addProperty("environment", config.connectionType.environment)
            if (config.connectionType == ConnectionType.NONE) ConnectionType.guess(config)?.let { addProperty("environment_guess", it.environment) }
            addProperty("access", config.effectiveAiAccess.name.lowercase())
            addProperty("readOnly", config.readOnly || config.confirmWrites)
            addProperty("writes", writeState(config))
          })
        }
      })
      addProperty("hidden", connections().size - visible.size)
    }
  }

  private fun listObjects(config: ConnectionConfig, path: List<String>): JsonElement {
    val columns = config.effectiveAiAccess.allows(AiAccess.COLUMNS)
    val nodes = withSession(config) { session ->
      var parent: DataNode? = null
      for (name in path) {
        parent = session.children(parent).firstOrNull { it.name == name } ?: throw McpToolError("No object \"$name\" in the path ${path.joinToString("/")}")
        if ((parent.kind == NodeKind.COLUMN || SchemaObjects.isTableFolder(parent)) && !columns) throw McpToolError("The access level of the connection does not show columns.")
      }
      session.children(parent)
    }
    return JsonArray().apply {
      // The folders below a table name the columns, so they need the column access too.
      for (node in nodes.filter { columns || it.kind != NodeKind.COLUMN && !SchemaObjects.isTableFolder(it) }) {
        add(JsonObject().apply {
          addProperty("name", node.name)
          addProperty("kind", node.kind.name.lowercase())
          if (columns) node.detail?.let { addProperty("detail", it) }
          addProperty("leaf", node.leaf)
        })
      }
    }
  }

  private fun describeTable(config: ConnectionConfig, table: String, schema: String?): JsonElement {
    if (!config.effectiveAiAccess.allows(AiAccess.COLUMNS)) throw McpToolError("The access level of the connection does not show columns.")
    val model = withSession(config) { it.completionModel() }
    val matches = model.tables.filter { it.name.equals(table, ignoreCase = true) && (schema == null || it.schema.equals(schema, ignoreCase = true)) }
    val info = matches.firstOrNull { it.name == table } ?: matches.firstOrNull() ?: throw McpToolError("No table \"$table\"")
    return JsonObject().apply {
      info.schema?.let { addProperty("schema", it) }
      addProperty("table", info.name)
      addProperty("view", info.isView)
      add("columns", JsonArray().apply { info.columns.forEach { add(it) } })
      add("foreignKeys", JsonArray().apply {
        for (key in model.foreignKeys.filter { it.fromTable == info.name && it.fromSchema == info.schema || it.toTable == info.name && it.toSchema == info.schema }) {
          add(JsonObject().apply {
            addProperty("from", listOfNotNull(key.fromSchema, key.fromTable).joinToString(".") + key.fromColumns.joinToString(", ", "(", ")"))
            addProperty("to", listOfNotNull(key.toSchema, key.toTable).joinToString(".") + key.toColumns.joinToString(", ", "(", ")"))
          })
        }
      })
    }
  }

  private fun runQuery(config: ConnectionConfig, sql: String, limit: Int, timeout: Int?, full: Boolean): JsonElement {
    if (config.kind == DataKind.CONSUL) throw McpToolError("Consul has no query language. Use read_key.")
    if (!config.kind.hasConsole) throw McpToolError("${config.kind.displayName} has no console. Use search_logs.")
    checkValues(config)
    if (sql.isBlank()) throw McpToolError("The statement is empty.")
    val rows = limit.coerceIn(1, if (full) MAX_FULL_ROWS else MAX_LIMIT)
    val seconds = (timeout ?: config.queryTimeout.takeIf { it > 0 } ?: DEFAULT_TIMEOUT).coerceIn(1, MAX_TIMEOUT)
    val result = withSession(config) { session ->
      if (WriteGuard.isWrite(session.consoleExtension, sql)) checkWrite(config)
      session.setStatementTimeout(seconds)
      // A session without a server limit stops by a cancel, a little after the limit.
      val watchdog = java.util.Timer("ReStudio MCP statement timeout", true).apply {
        schedule(object : java.util.TimerTask() {
          override fun run() {
            runCatching { session.cancel() }
          }
        }, (seconds + CANCEL_GRACE_SECONDS) * 1000L)
      }
      try {
        session.execute(sql)
      }
      finally {
        watchdog.cancel()
      }
    }
    return when (result) {
      is QueryResult.Message -> JsonObject().apply { addProperty("message", result.text) }
      is QueryResult.Table -> JsonObject().apply {
        add("columns", JsonArray().apply { result.columns.forEach { add(it) } })
        add("rows", JsonArray().apply {
          for (row in result.rows.take(rows)) add(JsonArray().apply { row.forEach { add(if (full || it == null) it else cutCell(it)) } })
        })
        addProperty("truncated", result.truncated || result.rows.size > rows)
      }
    }
  }

  private fun readKey(config: ConnectionConfig, key: String): JsonElement {
    if (config.kind != DataKind.CONSUL) throw McpToolError("read_key is only for Consul. Use run_query for ${config.kind.displayName}.")
    checkValues(config)
    val values = withSession(config) { session ->
      val consul = session.consul() ?: throw McpToolError("The connection is not a Consul connection.")
      if (key.isNotEmpty() && !key.endsWith("/")) return@withSession mapOf(key to consul.value(key))
      // Consul gives all the values of a folder in one answer, so the number of keys comes first.
      val count = consul.keys(key).size
      if (count == 0) throw McpToolError("No keys below \"$key\".")
      if (count > MAX_KEYS) throw McpToolError("\"$key\" has $count keys, and the limit is $MAX_KEYS. Use a deeper folder.")
      consul.values(key)
    }
    return JsonArray().apply {
      for ((name, bytes) in values) {
        add(JsonObject().apply {
          addProperty("key", name)
          val text = runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
          if (text != null) addProperty("value", text) else addProperty("base64", Base64.getEncoder().encodeToString(bytes))
        })
      }
    }
  }

  /** Runs the log tool [name]. The streams and the fields need the names, the records and the counts need the row values. */
  private fun logs(config: ConnectionConfig, name: String, arguments: JsonObject): JsonElement {
    if (!config.kind.hasLogs) throw McpToolError("${config.kind.displayName} has no log search. Use a Kibana, Graylog, Elasticsearch, OpenSearch or Grafana (Loki) connection.")
    if (name !in McpLogTools.NAME_TOOLS) checkValues(config)
    return withSession(config) { session ->
      val logs = (session as? LogSession)?.logs ?: throw McpToolError("${config.kind.displayName} has no log search.")
      McpLogTools.call(name, logs, arguments)
    }
  }

  /** Runs the Redis or Kafka tool [name]. The names need the names access, the values need the row values. */
  private fun stores(config: ConnectionConfig, name: String, arguments: JsonObject): JsonElement {
    val kinds = when (name) {
      in McpStoreTools.REDIS -> setOf(DataKind.REDIS)
      in McpStoreTools.KAFKA -> setOf(DataKind.KAFKA)
      in McpStoreTools.RABBIT -> setOf(DataKind.RABBITMQ)
      in McpStoreTools.GRAYLOG -> setOf(DataKind.GRAYLOG)
      else -> setOf(DataKind.ELASTICSEARCH, DataKind.KIBANA)
    }
    if (config.kind !in kinds) {
      throw McpToolError("$name needs a ${kinds.joinToString(" or ") { it.displayName }} connection, and \"${config.name}\" is ${config.kind.displayName}.")
    }
    if (name !in McpStoreTools.NAME_TOOLS) checkValues(config)
    return withSession(config) { session -> McpStoreTools.call(name, session, arguments) }
  }

  /** Runs the Grafana tool [name]. The data sources and the metric names need the names access, a query the row values. */
  private fun grafana(config: ConnectionConfig, name: String, arguments: JsonObject): JsonElement {
    if (config.kind != DataKind.GRAFANA) {
      throw McpToolError("$name needs a Grafana connection, and \"${config.name}\" is ${config.kind.displayName}.")
    }
    if (name !in McpGrafanaTools.NAME_TOOLS) checkValues(config)
    return withSession(config) { session ->
      McpGrafanaTools.call(name, session as? dev.restudio.data.grafana.GrafanaSession ?: throw McpToolError("$name needs a Grafana connection."), arguments)
    }
  }

  private fun checkValues(config: ConnectionConfig) {
    if (!config.effectiveAiAccess.allows(AiAccess.SAMPLE_ROWS)) {
      throw McpToolError("The access level of the connection does not allow row values. Set it to \"Schema and sample rows\" in the connection settings.")
    }
  }

  /**
   * Whether the MCP server writes to [config], and if not, why: off_in_settings, ai_read_only, read_only, confirm,
   * unknown_environment, looks_like_production or allowed. A connection without an environment can be a production
   * database, so the MCP server does not write to it. A connection whose name or host has a production word, but
   * whose environment is not production, gets no writes too. The user sets the environment in the connection settings.
   */
  private fun writeState(config: ConnectionConfig): String = when {
    !allowWrites() -> "off_in_settings"
    config.aiReadOnly -> "ai_read_only"
    WriteGuard.decide(config, write = true) == WriteDecision.DENY -> "read_only"
    WriteGuard.decide(config, write = true) == WriteDecision.CONFIRM -> "confirm"
    config.connectionType == ConnectionType.NONE -> "unknown_environment"
    config.connectionType != ConnectionType.PROD && ConnectionType.guess(config) == ConnectionType.PROD -> "looks_like_production"
    else -> "allowed"
  }

  private fun checkWrite(config: ConnectionConfig) {
    when (writeState(config)) {
      "off_in_settings" -> throw McpToolError("The statement changes data or schema. Writes from MCP are off in the ReStudio | Data AI settings.")
      "read_only" -> throw McpToolError("The connection is read-only.")
      "ai_read_only" -> throw McpToolError("The user does not allow changes from AI on this connection. Ask the user to make the change.")
      "looks_like_production" -> throw McpToolError("The name or the host of the connection looks like production, but its environment is " +
                                                    "${config.connectionType.name.lowercase()}. The MCP server writes only when the user corrects the environment.")
      "confirm" -> throw McpToolError("The connection asks the user to confirm each change. The MCP server cannot ask, so it refuses the change.")
      "unknown_environment" -> throw McpToolError("The environment of the connection is not set, so it can be a production database. " +
                                                  "The MCP server writes only when the user sets the environment in the connection settings.")
    }
  }

  private fun find(connection: String): ConnectionConfig {
    val all = visible()
    all.firstOrNull { it.id == connection }?.let { return it }
    val named = all.filter { it.name == connection }
    // The same name can exist in more than one environment, so a guess can reach the wrong database.
    if (named.size > 1) {
      throw McpToolError("More than one connection has the name \"$connection\". Use the id: " +
                         named.joinToString(", ") { "${it.id} (${it.kind.displayName}, ${it.connectionType.environment})" })
    }
    return named.singleOrNull() ?: throw McpToolError("No connection \"$connection\" that the AI can see. Call list_connections.")
  }

  /** Runs [block] with the session of [config]. Only one call at a time uses a session. A failed session closes. */
  private fun <T> withSession(config: ConnectionConfig, block: (DataSession) -> T): T {
    synchronized(locks.computeIfAbsent(config.id) { Any() }) {
      // A server closes an idle connection after its timeout. A dead session connects again.
      sessions[config.id]?.takeIf { !it.isAlive() }?.let { sessions.remove(config.id)?.closeQuietly() }
      val session = sessions[config.id] ?: try {
        DataConnector.connect(config, password(config), sshSecret(config)).also { sessions[config.id] = it }
      }
      catch (e: Exception) {
        throw McpToolError("Cannot connect: ${e.message ?: e.javaClass.simpleName}")
      }
      try {
        return block(session)
      }
      catch (e: McpToolError) {
        throw e
      }
      catch (e: Exception) {
        // A broken connection opens again on the next call.
        if (session.isBroken()) sessions.remove(config.id)?.closeQuietly()
        throw McpToolError(e.message ?: e.javaClass.simpleName)
      }
    }
  }

  private fun DataSession.isBroken(): Boolean = runCatching { children(null); false }.getOrDefault(true)

  override fun close() {
    sessions.values.forEach { it.closeQuietly() }
    sessions.clear()
  }

  private fun DataSession.closeQuietly() {
    try {
      close()
    }
    catch (e: Exception) {
      LOG.info("Cannot close the MCP session", e)
    }
  }

  companion object {
    const val DEFAULT_LIMIT = 100
    private const val UNKNOWN = "unknown"
    const val MAX_LIMIT = 1000
    private const val MAX_KEYS = 200
    private const val DEFAULT_TIMEOUT = 60
    private const val MAX_TIMEOUT = 600
    private const val CANCEL_GRACE_SECONDS = 5
    private const val MAX_CELL_TEXT = 2000
    private const val MAX_FULL_ROWS = 20

    private fun cutCell(text: String) = if (text.length <= MAX_CELL_TEXT) text else text.take(MAX_CELL_TEXT) + "… [${text.length - MAX_CELL_TEXT} more characters]"
    private val LOG = logger<McpTools>()

    private fun tool(name: String, description: String, properties: JsonObject, vararg required: String) = JsonObject().apply {
      addProperty("name", name)
      addProperty("description", description)
      add("inputSchema", JsonObject().apply {
        addProperty("type", "object")
        add("properties", properties)
        add("required", JsonArray().apply { required.forEach { add(it) } })
        addProperty("additionalProperties", false)
      })
    }

    private fun props(vararg entries: Pair<String, JsonObject>) = JsonObject().apply { entries.forEach { (name, schema) -> add(name, schema) } }

    private fun string(description: String) = JsonObject().apply {
      addProperty("type", "string")
      addProperty("description", description)
    }

    private fun stringArray(description: String) = JsonObject().apply {
      addProperty("type", "array")
      add("items", JsonParser.parseString("""{"type":"string"}"""))
      addProperty("description", description)
    }

    private fun JsonObject.text(name: String): String =
      get(name)?.takeIf { it.isJsonPrimitive }?.asString ?: throw McpToolError("The argument \"$name\" is missing.")

    private fun JsonObject.optionalText(name: String): String? = get(name)?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotEmpty() }
  }
}
