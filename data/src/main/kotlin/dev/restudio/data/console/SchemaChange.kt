package dev.restudio.data.console

/** Finds the console statements that change the completion names or the database tree. */
object SchemaChange {
  private val TREE = Regex("""(?i)^\s*(create|alter|drop|rename)\b|\.(insertOne|insertMany|drop|createIndex)\(""")
  private val USE = Regex("""(?i)^\s*use\b""")

  /** True when [text] can add, change or remove a row of the tree. */
  fun changesTree(text: String): Boolean = TREE.containsMatchIn(text)

  /** True when the completion must read its names again. `USE` selects a different database, but the tree stays the same. */
  fun changesNames(text: String): Boolean = changesTree(text) || USE.containsMatchIn(text)
}
