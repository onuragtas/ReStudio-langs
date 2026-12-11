package dev.restudio.data.model

import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * How a connection uses TLS.
 *
 * - [DISABLE]: no TLS.
 * - [REQUIRE]: TLS, but the certificate is not checked. This stops a passive listener, not an active attacker.
 * - [VERIFY]: TLS, and the certificate must chain to the CA file (or to a system CA) and match the host name.
 */
enum class TlsMode { DISABLE, REQUIRE, VERIFY }

/** Builds the TLS objects for the adapters that do not take a mode and a CA file themselves. */
object TlsSupport {
  fun sslContext(mode: TlsMode, caFile: String): SSLContext {
    val context = SSLContext.getInstance("TLS")
    val trust: X509TrustManager? = when {
      mode == TlsMode.REQUIRE -> TrustAll
      caFile.isNotEmpty() -> trustManager(Path.of(caFile))
      else -> null
    }
    context.init(null, trust?.let { arrayOf<TrustManager>(it) }, null)
    return context
  }

  fun hostnameVerifier(mode: TlsMode): HostnameVerifier =
    if (mode == TlsMode.VERIFY) HttpsURLConnection.getDefaultHostnameVerifier() else HostnameVerifier { _, _ -> true }

  /** A trust manager with the certificates of a PEM file, for example the CA of a managed database. */
  fun trustManager(pem: Path): X509TrustManager {
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keyStore(pem)) }
    return factory.trustManagers.filterIsInstance<X509TrustManager>().single()
  }

  /** The password of [pkcs12TrustStore]. The store holds only public CA certificates, so the password protects nothing. */
  val TRUST_STORE_PASSWORD: CharArray = "restudio".toCharArray()

  /** Writes the certificates of a PEM file into a temporary PKCS12 trust store, for a client that reads only a store file. */
  fun pkcs12TrustStore(pem: Path): Path {
    val file = Files.createTempFile("restudio-ca", ".p12")
    file.toFile().deleteOnExit()
    Files.newOutputStream(file).use { keyStore(pem, "PKCS12").store(it, TRUST_STORE_PASSWORD) }
    return file
  }

  private fun keyStore(pem: Path, type: String = KeyStore.getDefaultType()): KeyStore {
    val certificates = Files.newInputStream(pem).use { CertificateFactory.getInstance("X.509").generateCertificates(it) }
    require(certificates.isNotEmpty()) { "The file $pem has no certificate" }
    val store = KeyStore.getInstance(type).apply { load(null, null) }
    certificates.forEachIndexed { i, certificate -> store.setCertificateEntry("ca$i", certificate) }
    return store
  }

  /** For [TlsMode.REQUIRE] only: it accepts each certificate. */
  private object TrustAll : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
  }
}
