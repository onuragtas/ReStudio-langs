package dev.restudio.gitflow

/** A version such as `v1.0.518`: some letters, then numbers with dots. A version with a suffix, for example `-beta.1`, is not one. */
data class VersionNumber(val letters: String, val numbers: List<Int>) : Comparable<VersionNumber> {
  fun next(): VersionNumber = copy(numbers = numbers.dropLast(1) + (numbers.last() + 1))

  override fun compareTo(other: VersionNumber): Int {
    for (i in 0 until maxOf(numbers.size, other.numbers.size)) {
      val result = numbers.getOrElse(i) { 0 }.compareTo(other.numbers.getOrElse(i) { 0 })
      if (result != 0) return result
    }
    return 0
  }

  override fun toString(): String = letters + numbers.joinToString(".")

  companion object {
    private val PATTERN = Regex("""(\D*?)(\d{1,9}(?:\.\d{1,9})+)""")

    fun parse(text: String): VersionNumber? {
      val (letters, numbers) = PATTERN.matchEntire(text)?.destructured ?: return null
      return VersionNumber(letters, numbers.split('.').map(String::toInt))
    }

    /**
     * The version after the highest one in [released]. [started] has the versions of the hotfix branches: a colleague can
     * have the next version already. Only the branches with the same first numbers count.
     */
    fun next(released: Collection<String>, started: Collection<String>): String? {
      val last = released.mapNotNull(::parse).maxOrNull() ?: return null
      val line = last.numbers.dropLast(1)
      return (started.mapNotNull(::parse).filter { it.numbers.size == last.numbers.size && it.numbers.dropLast(1) == line } + last)
        .max().copy(letters = last.letters).next().toString()
    }
  }
}
