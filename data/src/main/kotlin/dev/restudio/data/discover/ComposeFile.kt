package dev.restudio.data.discover

import dev.restudio.data.model.DataKind

/** One service of a Docker Compose file. [ports] maps the port in the container to the port on this computer. */
internal class ComposeService(
  val name: String,
  val image: String,
  val ports: Map<Int, Int>,
  val environment: Map<String, String>,
  val command: String,
  val start: Int,
  val end: Int,
) {
  val kind: DataKind?
    get() {
      val product = image.substringBefore('@').substringAfterLast('/').substringBefore(':')
      // The web pages and the exporters of a database are not the database.
      if (Regex("(?i)express|commander|insight|exporter|admin|ui$|kibana|connect|registry|zookeeper|backup|proxy|bouncer|dashboards").containsMatchIn(product)) return null
      if (image.contains("mssql")) return DataKind.SQLSERVER
      if (product == "cp-server" || product == "redpanda") return DataKind.KAFKA
      if (product == "timescaledb" || product.startsWith("pgvector") || image.contains("pgvector")) return DataKind.POSTGRESQL
      if (product == "percona") return DataKind.MYSQL
      return KindWords.of(product)
    }
}

/** Reads the database services of a Docker Compose file. */
internal object ComposeFile {
  private val FILE_NAME = Regex("""^(docker-)?compose([.-].*)?\.ya?ml$""")

  fun isCompose(fileName: String): Boolean = FILE_NAME.matches(fileName.lowercase())

  fun services(settings: List<RawSetting>, environment: Map<String, String>): List<ComposeService> {
    val byName = settings.filter { it.name.startsWith("services.") }.groupBy { it.name.split('.')[1] }
    return byName.map { (name, values) ->
      fun path(setting: RawSetting) = setting.name.removePrefix("services.$name").removePrefix(".")
      fun resolve(text: String) = Placeholders.resolve(text) { environment[it] }
      val image = values.firstOrNull { path(it) == "image" }
      val variables = HashMap<String, String>()
      val ports = HashMap<Int, Int>()
      val long = HashMap<String, HashMap<String, String>>()
      for (setting in values) {
        val path = path(setting)
        val value = resolve(setting.value)
        when {
          // - POSTGRES_USER=app
          path.startsWith("environment.#") -> variables[value.substringBefore('=')] = value.substringAfter('=', "")
          path.startsWith("environment.") -> variables[path.removePrefix("environment.")] = value
          path.startsWith("ports.#") && path.count { it == '.' } > 1 -> long.getOrPut(path.substringBeforeLast('.')) { HashMap() }[path.substringAfterLast('.')] = value
          path.startsWith("ports") -> value.trim('[', ']').split(',').forEach { port(it.trim().trim('"', '\''))?.let { (inside, outside) -> ports[inside] = outside } }
        }
      }
      for (entry in long.values) {
        ports[entry["target"]?.toIntOrNull() ?: continue] = entry["published"]?.toIntOrNull() ?: continue
      }
      val command = values.filter { path(it).startsWith("command") }.joinToString(" ") { resolve(it.value) }
      val place = image ?: values.first()
      ComposeService(name, image?.value?.let(::resolve).orEmpty(), ports, variables, command, place.start, place.end)
    }
  }

  /** `5432:5432`, `127.0.0.1:55432:5432/tcp`. A port without a host port is not published on a fixed port. */
  private fun port(text: String): Pair<Int, Int>? {
    val parts = text.substringBefore('/').split(':')
    if (parts.size < 2) return null
    return (parts.last().toIntOrNull() ?: return null) to (parts[parts.size - 2].toIntOrNull() ?: return null)
  }

  fun target(service: ComposeService): Target? {
    val kind = service.kind ?: return null
    fun variable(vararg names: String) = names.firstNotNullOfOrNull { service.environment[it]?.ifEmpty { null } }
    val target = Target(kind, service.name, kind.defaultPort)
    when (kind) {
      DataKind.POSTGRESQL -> {
        target.user = variable("POSTGRES_USER", "POSTGRESQL_USERNAME") ?: "postgres"
        target.password = variable("POSTGRES_PASSWORD", "POSTGRESQL_PASSWORD")
        target.database = variable("POSTGRES_DB", "POSTGRESQL_DATABASE") ?: target.user
      }
      DataKind.MYSQL -> {
        target.user = variable("MYSQL_USER", "MARIADB_USER") ?: "root"
        target.password = if (target.user == "root") variable("MYSQL_ROOT_PASSWORD", "MARIADB_ROOT_PASSWORD") else variable("MYSQL_PASSWORD", "MARIADB_PASSWORD")
        target.database = variable("MYSQL_DATABASE", "MARIADB_DATABASE").orEmpty()
      }
      DataKind.MONGODB -> {
        // The root user logs in to "admin", as a connection with a user and no URL does.
        target.user = variable("MONGO_INITDB_ROOT_USERNAME").orEmpty()
        target.password = variable("MONGO_INITDB_ROOT_PASSWORD")
        target.database = variable("MONGO_INITDB_DATABASE").orEmpty()
      }
      DataKind.REDIS -> target.password = Regex("""--requirepass["',\s]+([^"',\s\]]+)""").find(service.command)?.groupValues?.get(1) ?: variable("REDIS_PASSWORD")
      DataKind.ELASTICSEARCH -> variable("ELASTIC_PASSWORD")?.let { target.user = "elastic"; target.password = it }
      DataKind.SQLSERVER -> { target.user = "sa"; target.password = variable("MSSQL_SA_PASSWORD", "SA_PASSWORD") }
      else -> Unit
    }
    // Kafka often has a second listener for this computer.
    if (kind == DataKind.KAFKA && kind.defaultPort !in service.ports) {
      service.ports.keys.filter { it in 9092..9099 || it in 19092..39099 }.minOrNull()?.let { target.port = it }
    }
    return target
  }
}
