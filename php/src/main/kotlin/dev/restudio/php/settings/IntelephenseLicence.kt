package dev.restudio.php.settings

import com.google.gson.JsonObject
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe

/**
 * The Intelephense licence key. It is in the password store of the IDE ([PasswordSafe]), never in a settings file.
 *
 * Intelephense reads the key from the `licenceKey` initialization option. The key enables the paid features,
 * for example rename and the code actions. Call the functions only in a background thread, because the password
 * store can be slow.
 */
object IntelephenseLicence {
  private val attributes = CredentialAttributes(generateServiceName("ReStudio PHP", "Intelephense licence key"))

  /** The stored key, or `null` when there is no key. */
  fun get(): String? = PasswordSafe.instance.getPassword(attributes)?.trim()?.ifEmpty { null }

  /** Stores [key]. An empty key removes the stored key. */
  fun set(key: String?) {
    val value = key?.trim()?.ifEmpty { null }
    PasswordSafe.instance.set(attributes, value?.let { Credentials("intelephense", it) })
  }

  /**
   * The Intelephense initialization options with the licence key [key]. The other options in [existing] stay.
   * Without a key, the result is [existing]. LSP4IJ gives the options as a map, a [JsonObject] or `null`.
   *
   * The key is in the `initialize` request. Thus the LSP trace files and the LSP console of LSP4IJ show it when the user
   * enables the trace.
   */
  fun initializationOptions(existing: Any?, key: String?): Any? {
    val value = key?.trim()?.ifEmpty { null } ?: return existing
    return when (existing) {
      is JsonObject -> existing.deepCopy().apply { addProperty(LICENCE_OPTION, value) }
      is Map<*, *> -> existing.entries.associate { (name, option) -> name.toString() to option } + (LICENCE_OPTION to value)
      else -> mapOf(LICENCE_OPTION to value)
    }
  }

  /** The name of the initialization option. Intelephense uses the British spelling. */
  const val LICENCE_OPTION: String = "licenceKey"
}
