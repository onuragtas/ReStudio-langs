package dev.restudio.data.mongo

/** The choice between the modern and the legacy MongoDB driver for [dev.restudio.data.model.MongoDriver.AUTO]. */
object MongoDriverChoice {
  private const val INCOMPATIBLE = "com.mongodb.MongoIncompatibleDriverException"
  private val WIRE_VERSION = Regex("""wire version \d+, but this version of the driver requires""", RegexOption.IGNORE_CASE)

  /**
   * True when [error] of the modern driver tells that the server is too old for it. Then the legacy driver can
   * connect. Other errors, for example a wrong password or a timeout, are also errors of the legacy driver.
   */
  fun needsLegacy(error: Throwable): Boolean =
    generateSequence(error) { it.cause.takeIf { cause -> cause !== it } }.take(MAX_CAUSES).any {
      it.javaClass.name == INCOMPATIBLE || WIRE_VERSION.containsMatchIn(it.message.orEmpty())
    }

  private const val MAX_CAUSES = 10
}
