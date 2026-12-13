package dev.restudio.data.console

/** Finds the console statements that change the completion names or the database tree. */
object SchemaChange {
  private val TREE = Regex("""(?i)^\s*(create|alter|drop|rename)\b|\.(drop|createIndex)\(""")
  private val NAMES = Regex("""(?i)^\s*use\b|\.(insertOne|insertMany)\(""")

  /** True when [text] can add, change or remove a row of the tree. */
  fun changesTree(text: String): Boolean = TREE.containsMatchIn(text)

  /**
   * True when the completion must read its names again. `USE` selects a different database, and an insert can bring new
   * fields. The tree usually stays the same. Only the first insert into a new collection adds a row to it.
   */
  fun changesNames(text: String): Boolean = changesTree(text) || NAMES.containsMatchIn(text)
}
