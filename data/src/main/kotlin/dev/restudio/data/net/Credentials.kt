package dev.restudio.data.net

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.restudio.data.DataBundle
import dev.restudio.data.backup.Backups
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import javax.security.auth.Subject
import javax.security.auth.kerberos.KerberosPrincipal
import javax.security.auth.login.AppConfigurationEntry
import javax.security.auth.login.Configuration
import javax.security.auth.login.LoginContext
import javax.security.auth.login.LoginException

/**
 * Where the password of a connection comes from. The IDE asks each time it connects and saves no such password, so a
 * changed password or a short token works. The tools use the logins that the user has in the terminal.
 */
enum class LoginSource(val key: String, val needsReference: Boolean = false, val isAws: Boolean = false) {
  PASSWORD("password"),
  COMMAND("command", needsReference = true),
  PGPASS("pgpass"),
  VAULT("vault", needsReference = true),
  AWS_SECRET("aws", needsReference = true, isAws = true),
  AZURE_SECRET("azure", needsReference = true),
  GCP_SECRET("gcp", needsReference = true),
  AWS_IAM("iam", isAws = true),
  ENTRA_ID("entra"),
  KERBEROS("kerberos");

  fun fits(kind: DataKind): Boolean = when (this) {
    PGPASS -> kind == DataKind.POSTGRESQL
    AWS_IAM -> kind == DataKind.POSTGRESQL || kind == DataKind.MYSQL
    ENTRA_ID -> kind in setOf(DataKind.POSTGRESQL, DataKind.MYSQL, DataKind.SQLSERVER, DataKind.REDIS)
    KERBEROS -> kind in setOf(DataKind.POSTGRESQL, DataKind.MYSQL, DataKind.SQLSERVER, DataKind.ORACLE)
    else -> !kind.usesFile
  }
}

/** A user name and a password. A null [user] means the user of the connection. */
data class Login(val user: String?, val password: String?)

object Credentials {
  /** The login for [config]. [stored] is the password of the password safe. The call can run a tool, so it blocks. */
  fun read(config: ConnectionConfig, stored: String?): Login {
    val reference = config.loginReference.trim()
    val field = config.loginField.trim()
    if (config.login.needsReference && reference.isEmpty()) throw IllegalStateException(DataBundle.message("login.error.reference"))
    return when (config.login) {
      LoginSource.PASSWORD -> Login(null, stored)
      LoginSource.KERBEROS -> Login(null, null)
      LoginSource.COMMAND -> secret(CommandTool.shell(reference), field)
      LoginSource.PGPASS -> Login(null, pgpass(config))
      LoginSource.VAULT -> vault(CommandTool.output(vaultArgs(reference)), field)
      LoginSource.AWS_SECRET -> secret(CommandTool.output(awsArgs(reference, config)), field)
      LoginSource.AZURE_SECRET -> secret(CommandTool.output(azureArgs(reference)), field)
      LoginSource.GCP_SECRET -> secret(CommandTool.output(gcpArgs(reference)), field)
      LoginSource.AWS_IAM -> Login(null, CommandTool.output(iamArgs(config)))
      LoginSource.ENTRA_ID -> Login(null, CommandTool.output(entraArgs(config.kind)))
    }
  }

  /** A dynamic login has "creds" in its path, and `vault read` makes it. The other paths are key-value secrets. */
  fun vaultArgs(path: String): List<String> =
    if ("/creds/" in path) listOf("vault", "read", "-format=json", path) else listOf("vault", "kv", "get", "-format=json", path)

  /** An ARN has its region. */
  fun awsArgs(id: String, config: ConnectionConfig): List<String> {
    val region = id.split(':').takeIf { it.size > 5 && it[0] == "arn" }?.get(3)
    val options = if (region != null && config.awsRegion.isBlank()) ProcessTunnel.awsOptions(config) + listOf("--region", region) else ProcessTunnel.awsOptions(config)
    return listOf("aws", "secretsmanager", "get-secret-value", "--secret-id", id, "--query", "SecretString", "--output", "text") + options
  }

  /** The address of the secret, or `vault/secret`. */
  fun azureArgs(reference: String): List<String> {
    val name = if (reference.startsWith("https://")) listOf("--id", reference)
    else listOf("--vault-name", reference.substringBefore('/'), "--name", reference.substringAfter('/'))
    return listOf("az", "keyvault", "secret", "show") + name + listOf("--query", "value", "--output", "tsv")
  }

  /** `projects/P/secrets/S/versions/V`, or only the name of the secret in the project of the terminal. */
  fun gcpArgs(reference: String): List<String> {
    val parts = reference.split('/')
    fun part(name: String) = parts.getOrNull(parts.indexOf(name).takeIf { it >= 0 }?.plus(1) ?: -1)
    return listOf("gcloud", "secrets", "versions", "access", part("versions") ?: "latest", "--secret=${part("secrets") ?: reference}") +
           listOfNotNull(part("projects")?.let { "--project=$it" })
  }

  fun iamArgs(config: ConnectionConfig): List<String> =
    listOf("aws", "rds", "generate-db-auth-token", "--hostname", config.host.trim(), "--port", config.port.toString(), "--username", config.user.trim()) +
    ProcessTunnel.awsOptions(config)

  fun entraArgs(kind: DataKind): List<String> {
    val resource = when (kind) {
      DataKind.SQLSERVER -> "https://database.windows.net/"
      DataKind.REDIS -> "https://redis.azure.com"
      else -> "https://ossrdbms-aad.database.windows.net"
    }
    return listOf("az", "account", "get-access-token", "--resource", resource, "--query", "accessToken", "--output", "tsv")
  }

  /** The secret of a managed database is a JSON text with the user name and the password. Another text is the password. */
  fun secret(text: String, field: String): Login {
    val json = runCatching { JsonParser.parseString(text) }.getOrNull() as? JsonObject ?: return Login(null, text)
    return login(json, field)
  }

  fun vault(text: String, field: String): Login {
    val data = JsonParser.parseString(text).asJsonObject.getAsJsonObject("data")
    // The version 2 of the key-value store has one more level.
    return login((data.get("data") as? JsonObject)?.takeIf { data.has("metadata") } ?: data, field)
  }

  private fun login(json: JsonObject, field: String): Login {
    fun text(name: String) = json.get(name)?.takeIf { it.isJsonPrimitive }?.asString
    val name = field.ifEmpty { "password" }
    val password = text(name) ?: throw IllegalStateException(DataBundle.message("login.error.field", name))
    return Login(text("username") ?: text("user"), password)
  }

  private fun pgpass(config: ConnectionConfig): String? {
    val parts = Backups.urlParts(config)
    val file = System.getenv("PGPASSFILE")?.let(Path::of) ?: Path.of(System.getProperty("user.home"), ".pgpass")
    if (!Files.isReadable(file)) throw IllegalStateException(DataBundle.message("login.error.pgpass.file", file))
    val user = parts?.user?.ifEmpty { null } ?: config.user.trim()
    val database = (parts?.database ?: config.database.trim()).ifEmpty { "postgres" }
    return pgpass(Files.readAllLines(file), parts?.host ?: config.host.trim(), parts?.port ?: config.port, database, user)
           ?: throw IllegalStateException(DataBundle.message("login.error.pgpass", file, config.host))
  }

  /** The first line that fits: `host:port:database:user:password`. A `*` fits all, and a backslash escapes `:` and `\`. */
  fun pgpass(lines: List<String>, host: String, port: Int, database: String, user: String): String? {
    val wanted = listOf(host, port.toString(), database, user)
    for (line in lines) {
      if (line.isBlank() || line.startsWith("#")) continue
      val fields = mutableListOf(StringBuilder())
      var i = 0
      while (i < line.length) {
        val c = line[i]
        if (c == '\\' && i + 1 < line.length) fields.last().append(line[++i])
        else if (c == ':' && fields.size < 5) fields += StringBuilder()
        else fields.last().append(c)
        i++
      }
      if (fields.size == 5 && wanted.indices.all { fields[it].toString() == "*" || fields[it].toString() == wanted[it] }) return fields[4].toString()
    }
    return null
  }
}

/** Uses the Kerberos ticket of the user, for example from `kinit` or from the login to the company network. */
object Kerberos {
  /** [cache] is the file of the tickets. Null means the usual place. */
  fun login(cache: String? = null): Subject {
    val options = buildMap {
      put("useTicketCache", "true")
      put("doNotPrompt", "true")
      if (cache != null) put("ticketCache", cache)
    }
    val entry = AppConfigurationEntry("com.sun.security.auth.module.Krb5LoginModule", AppConfigurationEntry.LoginModuleControlFlag.REQUIRED, options)
    val configuration = object : Configuration() {
      override fun getAppConfigurationEntry(name: String): Array<AppConfigurationEntry> = arrayOf(entry)
    }
    try {
      return LoginContext("ReStudio", Subject(), null, configuration).apply { login() }.subject
    }
    catch (e: LoginException) {
      throw IllegalStateException(DataBundle.message("login.error.kerberos", e.message.orEmpty()), e)
    }
  }

  /** The name of the user without the realm, which most servers use as the database user. */
  fun user(subject: Subject): String? = subject.getPrincipals(KerberosPrincipal::class.java).firstOrNull()?.name?.substringBefore('@')

  fun <T> run(subject: Subject, block: () -> T): T = try {
    Subject.callAs(subject, Callable { block() })
  }
  catch (e: java.util.concurrent.CompletionException) {
    throw e.cause ?: e
  }
}
