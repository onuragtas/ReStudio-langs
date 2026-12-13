package dev.restudio.data.jdbc

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/** A JDBC URL with the user and the password that the native URL held. */
data class JdbcTarget(val url: String, val user: String?, val password: String?)

/**
 * Changes a native connection URL to a JDBC URL.
 *
 * The applications keep a database URL in the native form, for example `DATABASE_URL=postgresql://app:pw@db/shop`. The
 * JDBC drivers do not accept this form, and they do not take the user and the password from the authority. A JDBC
 * URL stays as it is.
 */
object NativeUrls {
  /** The native schemes of each dialect. The MariaDB driver serves MySQL too. */
  val SCHEMES: Map<JdbcDialect, List<String>> = mapOf(
    JdbcDialect.POSTGRESQL to listOf("postgresql://", "postgres://"),
    JdbcDialect.MYSQL to listOf("mysql://", "mariadb://"),
  )

  private val JDBC_PREFIX = mapOf(JdbcDialect.POSTGRESQL to "jdbc:postgresql://", JdbcDialect.MYSQL to "jdbc:mariadb://")

  fun toJdbc(url: String, dialect: JdbcDialect): JdbcTarget {
    val scheme = SCHEMES[dialect]?.firstOrNull { url.startsWith(it, ignoreCase = true) } ?: return JdbcTarget(url, null, null)
    val rest = url.substring(scheme.length)
    // The authority ends at the first "/" or "?". A password can hold "@", so the user part ends at the last "@".
    val authorityEnd = rest.indexOfAny(charArrayOf('/', '?')).let { if (it < 0) rest.length else it }
    val authority = rest.substring(0, authorityEnd)
    val at = authority.lastIndexOf('@')
    val hosts = authority.substring(at + 1)
    val userInfo = if (at < 0) null else authority.substring(0, at)
    val colon = userInfo?.indexOf(':') ?: -1
    val user = userInfo?.let { if (colon < 0) it else it.substring(0, colon) }?.let(::decode)?.takeIf { it.isNotEmpty() }
    val password = userInfo?.takeIf { colon >= 0 }?.substring(colon + 1)?.let(::decode)?.takeIf { it.isNotEmpty() }
    return JdbcTarget(JDBC_PREFIX.getValue(dialect) + hosts + rest.substring(authorityEnd), user, password)
  }

  private fun decode(text: String): String = URLDecoder.decode(text.replace("+", "%2B"), StandardCharsets.UTF_8)
}
