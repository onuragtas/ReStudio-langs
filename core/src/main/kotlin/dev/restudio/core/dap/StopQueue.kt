package dev.restudio.core.dap

/**
 * The stops of a program with more than one process, for example the workers of a test run.
 *
 * A session of the IDE shows one stop. A second process that stopped took the place of the first one, and nothing let the
 * first one go on. So this shows the second stop after the user resumes the first process.
 */
internal class StopQueue<T : Any> {
  private var shown: T? = null
  private val waiting = ArrayDeque<Pair<T, () -> Unit>>()

  /** [process] stopped. [show] runs now, or after the other process goes on. */
  fun stopped(process: T, show: () -> Unit) {
    synchronized(this) {
      if (shown != null && shown !== process) {
        waiting += process to show
        return
      }
      shown = process
    }
    show()
  }

  /** The user resumed [process], or it ended. A step does not count, because the user goes on with the same process. */
  fun goesOn(process: T) {
    val next = synchronized(this) {
      waiting.removeAll { it.first === process }
      if (shown !== process) return
      waiting.removeFirstOrNull().also { shown = it?.first }
    }
    next?.second?.invoke()
  }
}
