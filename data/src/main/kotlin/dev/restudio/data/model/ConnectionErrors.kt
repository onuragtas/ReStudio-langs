package dev.restudio.data.model

import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.sql.SQLNonTransientConnectionException
import java.sql.SQLRecoverableException

/** Finds the errors of a broken connection in the exceptions of the drivers. */
object ConnectionErrors {
  /** The call failed because the connection broke. The session connected again or connects with the next call. */
  class LostException(message: String, cause: Throwable?) : IllegalStateException(message, cause)

  private val CLOSED = listOf(
    "connection is closed", "connection has been closed", "connection closed", "this connection has been closed",
    "no operations allowed after connection closed", "closed connection", "connection is not open",
  )
  private val LOST = CLOSED + listOf(
    "communications link failure", "connection reset", "broken pipe", "socket closed", "unexpected end of stream",
    "connection refused", "an i/o error occurred", "connection timed out", "read timed out",
    "terminating connection", "server has gone away", "lost connection", "connection was killed", "08s01", "08003", "08006",
  )

  /** True when [error] or one of its causes says that the connection is broken. */
  fun isLost(error: Throwable): Boolean = causes(error).any { cause ->
    cause is SQLNonTransientConnectionException || cause is SQLRecoverableException || cause is SocketException || cause is EOFException ||
    (cause as? java.sql.SQLException)?.sqlState?.startsWith("08") == true || cause.javaClass.name.contains("JedisConnectionException") ||
    cause is IOException && LOST.any { it in cause.message.orEmpty().lowercase() } || LOST.any { it in cause.message.orEmpty().lowercase() }
  }

  /**
   * True when the driver refused the call because the connection was closed before it. Then the server did not get the
   * statement, and it can run again on a new connection.
   */
  fun isClosedBefore(error: Throwable): Boolean = causes(error).any { cause -> CLOSED.any { it in cause.message.orEmpty().lowercase() } }

  private fun causes(error: Throwable): Sequence<Throwable> = generateSequence(error) { it.cause?.takeIf { cause -> cause !== it } }.take(10)
}
