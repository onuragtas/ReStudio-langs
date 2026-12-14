package dev.restudio.data.discover

import dev.restudio.data.model.ConnectionType
import dev.restudio.data.model.DataKind

/** What the scan knows about the files around the scanned file. */
class ScanContext internal constructor(
  /** The variables of the `.env` file. */
  internal val environment: Map<String, String> = emptyMap(),
  /** The services of the Docker Compose file. */
  internal val services: List<ComposeService> = emptyList(),
  /** Gives the absolute path of an existing SQLite file, or null. */
  internal val sqliteFile: (String) -> String? = { null },
  /** The names of the folders in the project that contain the file. The nearest folder is the first. */
  internal val folders: List<String> = emptyList(),
) {
  companion object {
    /** Reads the text of the `.env` file and of the Docker Compose files. */
    fun of(environmentText: String?, composeTexts: List<String>, folders: List<String> = emptyList(), sqliteFile: (String) -> String? = { null }): ScanContext {
      val environment = environmentText?.let(::variables).orEmpty()
      return ScanContext(environment, composeTexts.flatMap { ComposeFile.services(SettingsFiles.yaml(it), environment) }, sqliteFile, folders)
    }

    internal fun variables(text: String): Map<String, String> {
      val raw = SettingsFiles.environment(text).associate { it.name to it.value }
      return raw.mapValues { (name, value) -> Placeholders.resolve(value) { raw[it]?.takeIf { _ -> it != name } } }
    }
  }
}

/**
 * Finds database connections in the text of a project file. It reads the settings files (`.env`, YAML, properties, TOML,
 * INI, XML, Docker Compose) and the literals in the source code of each language. It only reads text: it runs no code and
 * opens no connection.
 */
object ConnectionScanner {
  const val MAX_SIZE: Int = 512 * 1024

  /** A cheap check, so the scan does not read the tokens of a file that cannot have a connection. A regex is 20 times slower here. */
  private val SIGNS = listOf(
    "postgres", "pgsql", "psycopg", "asyncpg", "sql:", "mysql", "mariadb", "sqlite", "redis", "valkey", "mongo", "kafka", "elastic", "opensearch", "oracle",
    "sqlserver", "mssql", "sqlsrv", "cassandra", "5432", "3306", "6379", "27017", "9092", ":9200", ":1433", ":1521", ":9042",
    "dbhost", "db_host", "dbserver", "db_server", "database", "datasource", "data source", "initial catalog", "dbname", "jdbc:")

  private fun hasSign(text: String): Boolean = text.lowercase().let { lower -> SIGNS.any { it in lower } }

  private val CODE = setOf("go", "php", "java", "kt", "kts", "groovy", "gradle", "scala", "py", "rb", "js", "mjs", "cjs", "ts", "mts", "cts", "jsx", "tsx", "vue", "svelte",
                           "cs", "fs", "vb", "rs", "c", "cc", "cpp", "h", "hpp", "swift", "dart", "ex", "exs", "clj", "lua", "pl", "json", "json5", "jsonc", "tf", "tfvars", "hcl", "conf", "ipynb")

  private enum class Format { ENVIRONMENT, YAML, PROPERTIES, SECTIONS, XML, CODE }

  private fun format(fileName: String): Format? {
    val name = fileName.lowercase()
    val extension = name.substringAfterLast('.', "")
    return when {
      name == ".env" || name.startsWith(".env.") || extension == "env" || name == ".envrc" || name.startsWith("dockerfile") || extension in setOf("sh", "bash", "zsh") -> Format.ENVIRONMENT
      extension == "yml" || extension == "yaml" -> Format.YAML
      extension == "properties" -> Format.PROPERTIES
      extension in setOf("toml", "ini", "cfg", "cnf") -> Format.SECTIONS
      extension in setOf("xml", "config") -> Format.XML
      extension in CODE -> Format.CODE
      else -> null
    }
  }

  /** True when the scan reads this kind of file. */
  fun reads(fileName: String): Boolean = format(fileName) != null

  /** True for a template such as `.env.example`. Its values are examples when the real file is next to it. */
  fun isTemplate(fileName: String): Boolean = Regex("""(?i)\.(example|sample|dist|template|tpl)(\.|$)""").containsMatchIn(fileName)

  fun scan(fileName: String, text: String, context: ScanContext = ScanContext()): List<FoundConnection> {
    val format = format(fileName)
    if (format == null || text.length > MAX_SIZE || !hasSign(text)) return emptyList()
    val extension = fileName.substringAfterLast('.', "").lowercase()
    val names = HashMap<Int, String>()
    fun read(raw: List<RawSetting>): List<FoundTarget> {
      for (one in raw) names.putIfAbsent(one.start, one.name)
      return settings(raw, text, context)
    }
    val targets = when (format) {
      Format.CODE -> CodeScan(text, extension, context.environment).run()
      Format.ENVIRONMENT -> read(SettingsFiles.environment(text))
      Format.PROPERTIES -> read(SettingsFiles.properties(text))
      Format.SECTIONS -> read(SettingsFiles.sections(text))
      Format.XML -> read(SettingsFiles.xml(text))
      Format.YAML -> {
        val raw = SettingsFiles.yaml(text)
        if (!ComposeFile.isCompose(fileName)) read(raw)
        else {
          val services = ComposeFile.services(raw, context.environment)
          val all = services.mapNotNull { service -> ComposeFile.target(service)?.let(ConnectionText::clean)?.let { FoundTarget(it, service.start, service.end) } } +
                    read(raw.map(::composeSetting))
          return finish(all, fileName, text, ScanContext(context.environment, services, context.sqliteFile, context.folders), names, compose = true)
        }
      }
    }
    return finish(targets, fileName, text, context, names, compose = false)
  }

  /** `- DATABASE_URL=...` in the `environment` list of a service. */
  private fun composeSetting(raw: RawSetting): RawSetting {
    val match = Regex("""^([A-Z_][A-Z0-9_]*)=(.*)$""").find(raw.value)
    if (match == null || ".environment.#" !in raw.name) return raw
    val start = raw.start + match.groupValues[1].length + 1
    return RawSetting(raw.name.substringBeforeLast('.') + "." + match.groupValues[1], match.groupValues[2], start, raw.end)
  }

  /** A YAML list with one server in each line is one cluster: `- redis1:7001`, `- redis2:7002`. */
  private fun joinNodes(all: List<RawSetting>): List<RawSetting> {
    val result = ArrayList<RawSetting>()
    for (one in all) {
      val last = result.lastOrNull()
      val parent = one.name.substringBeforeLast(".#", "")
      if (parent.isEmpty() || '.' in one.name.substringAfterLast(".#") || !LiteralNodes.isNode(one.value)) result += one
      else if (last?.name == parent) result[result.lastIndex] = RawSetting(parent, last.value + "," + one.value, last.start, last.end)
      else result += RawSetting(parent, one.value, one.start, one.end)
    }
    return result
  }

  private fun settings(raw: List<RawSetting>, text: String, context: ScanContext): List<FoundTarget> {
    val own = raw.associate { it.name to it.value }
    fun resolve(setting: RawSetting): String {
      fun value(name: String, depth: Int): String? {
        val direct = own[name]?.takeIf { name != setting.name && depth < 4 } ?: return context.environment[name]
        return Placeholders.resolve(direct) { value(it, depth + 1) }
      }
      return Placeholders.resolve(setting.value) { value(it, 0) }
    }
    val list = joinNodes(raw.map { RawSetting(it.name, resolve(it), it.start, it.end) }).map { Setting(KindWords.words(it.name), it.value, it.start, it.end) }
    val fileKind = KindWords.onlyOne(text)
    val found = SettingGroups.find(list, GroupScope(fileKind = fileKind)).toMutableList()
    for (setting in list) {
      val value = setting.value ?: continue
      if (found.any { it.start == setting.start }) continue
      val kind = setting.words.asReversed().firstNotNullOfOrNull { KindWords.of(it) }
      val target = ConnectionText.parse(value, kind ?: fileKind) ?: LiteralNodes.parse(value, kind) ?: continue
      ConnectionText.clean(target)?.let { found += FoundTarget(it, setting.start, setting.end) }
    }
    return found
  }

  /** [names] has the names of the settings by their offset. */
  private fun finish(
    targets: List<FoundTarget>, fileName: String, text: String, context: ScanContext, names: Map<Int, String>, compose: Boolean,
  ): List<FoundConnection> {
    val fileType = sequenceOf(fileName).plus(context.folders).map(EnvironmentWords::of).firstOrNull { it != ConnectionType.NONE } ?: ConnectionType.NONE
    val result = ArrayList<FoundConnection>()
    val places = context.services.mapTo(HashSet()) { it.start }
    for (found in targets) {
      val target = found.target
      var note = FoundNote.NONE
      if (target.kind.usesFile) target.file = context.sqliteFile(target.file) ?: continue
      else if (target.url.isEmpty()) {
        val service = target.host
        note = publish(target, context.services)
        // The service is already in the list with its image, so another service that uses it adds nothing.
        if (compose && note == FoundNote.NOT_PUBLISHED && result.any { it.config.kind == target.kind } && found.start !in places) {
          if (context.services.any { it.name == service.substringBefore(':') && it.kind == target.kind }) continue
        }
      }
      val setting = names[found.start] ?: settingBefore(text, found.start)
      val config = target.toConfig().also {
        FoundConnection.useType(it, typeOf(if (target.url.isEmpty()) target.host else UrlAddress.of(target.url), setting, fileType))
        it.name = listOf(it.database, it.file.substringAfterLast('/').substringAfterLast('\\')).firstOrNull { name -> name.isNotEmpty() && (it.kind != DataKind.REDIS || name.toIntOrNull() == null) }
                  ?: it.kind.displayName.substringBefore(" /")
      }
      val connection = FoundConnection(config, target.password, found.start, found.end, note, setting)
      val same = result.indexOfFirst { FoundConnection.sameTarget(it.config, config) }
      // Two places name the same database. The one with more details wins.
      if (same < 0) result += connection
      else if (details(connection) > details(result[same]) && !compose) result[same] = connection
    }
    return result.sortedBy { it.start }
  }

  internal fun details(found: FoundConnection): Int =
    listOf(found.config.database.isNotEmpty(), found.config.user.isNotEmpty(), found.password != null, found.note == FoundNote.NONE).count { it }

  /** A program in Docker uses the service name and the inner port. This computer needs the published port. */
  private fun publish(target: Target, services: List<ComposeService>): FoundNote {
    if (target.host == "host.docker.internal") { target.host = "localhost"; return FoundNote.NONE }
    val nodes = if (',' in target.host) target.host.split(',').map { ConnectionText.split(it.trim()) ?: return FoundNote.NONE } else listOf(target.host to target.port)
    var note = FoundNote.NONE
    val mapped = nodes.map { (host, port) ->
      val bare = host.removePrefix("http://").removePrefix("https://")
      val name = bare.substringBefore(':')
      val service = services.firstOrNull { it.name == name }
      if (service == null) {
        if ('.' !in name && !name.startsWith("[") && name.lowercase() != "localhost") note = FoundNote.CONTAINER_HOST
        return@map host to port
      }
      val inner = bare.substringAfter(':', "").trimEnd('/').toIntOrNull() ?: port ?: target.kind.defaultPort
      val outer = service.ports[inner]
      if (outer == null) { note = FoundNote.NOT_PUBLISHED; host to port } else "localhost" to outer
    }
    if (mapped.size == 1) { target.host = mapped.single().first; target.port = mapped.single().second }
    else target.host = mapped.joinToString(",") { (host, port) -> if (port == null) host else "$host:$port" }
    return note
  }

  /**
   * The environment from the host, the setting and the file. A name with "prod" always wins, because PROD is the safe
   * choice. Without a name, a database on this computer is for development.
   */
  private fun typeOf(address: String, setting: String, fileType: ConnectionType): ConnectionType {
    val types = listOf(EnvironmentWords.of(setting), fileType, EnvironmentWords.ofHost(address))
    return types.firstOrNull { it == ConnectionType.PROD } ?: types.firstOrNull { it != ConnectionType.NONE }
           ?: if (address.isNotEmpty() && EnvironmentWords.isThisComputer(address)) ConnectionType.DEV else ConnectionType.NONE
  }

  /** The name in the code before a value: `$dsn = "`, `'host' => '`, `define('DB_HOST', '`. */
  private fun settingBefore(text: String, start: Int): String {
    val line = text.substring(text.lastIndexOf('\n', (start - 1).coerceAtLeast(0)) + 1, start)
    return (DEFINE.find(line) ?: ASSIGNMENT.find(line))?.groupValues?.get(1).orEmpty()
  }

  private val DEFINE = Regex("""define\s*\(\s*['"](\w+)['"]\s*,\s*['"]?$""")
  private val ASSIGNMENT = Regex("""^\s*(?:\w+\s+){0,4}['"]?\$?([\w.-]+)['"]?\s*(?:=>|:=|[:=])\s*[rfb@]?['"`]?$""")
}
