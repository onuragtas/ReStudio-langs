package dev.restudio.gitflow

import java.time.Instant

data class FlowCommit(val hash: String, val parents: List<String>, val author: String, val date: Instant, val subject: String, val body: String) {
  val isMerge: Boolean get() = parents.size > 1

  /** The task numbers in the message. */
  val tasks: Set<String> get() = Tasks.find("$subject\n$body")
}

/** The task numbers of an issue tracker, for example `SHOP-12`. */
object Tasks {
  private val PATTERN = Regex("""(?<![A-Za-z0-9-])[A-Z][A-Z0-9]+-\d+(?![A-Za-z0-9])""")

  /** These words look like a task number. */
  private val OTHER = setOf("UTF", "SHA", "ISO", "RFC", "CVE", "MD", "AES", "TLS", "HTTP")

  fun find(text: String): Set<String> = PATTERN.findAll(text).map { it.value }.filter { it.substringBeforeLast('-') !in OTHER }.toCollection(LinkedHashSet())
}

/** A change that the IDE can undo: a commit, or a merge with all its commits. [base] is the state before it. */
data class Change(val hash: String, val base: String, val isMerge: Boolean, val title: String, val author: String, val date: Instant)

/**
 * One step of the production branch: a version with its [tags], or a commit or a merge request without a version.
 * [commits] are the commits that came with a merge.
 */
class HistoryEntry(val commit: FlowCommit, val tags: List<String>, val commits: List<FlowCommit>) {
  /** The version that delivered this step. A step without a tag goes out with the next version. */
  var deliveredIn: String? = null
    internal set

  /** True when a later step took this one back. */
  var isUndone: Boolean = false
    internal set

  val isVersion: Boolean get() = tags.isNotEmpty()
  val title: String get() = tags.firstOrNull() ?: commit.subject
  val tasks: Set<String> get() = commits.flatMapTo(commit.tasks.toCollection(LinkedHashSet())) { it.tasks }

  /** The commits without the merges, because a merge has no change of its own. */
  val ownCommits: List<FlowCommit> get() = commits.filter { !it.isMerge }

  /** Null for the first commit of the repository. */
  val change: Change? get() = commit.parents.firstOrNull()?.let { Change(commit.hash, it, commit.isMerge, title, commit.author, commit.date) }
}

/** A change that belongs to a task, in the step [entry]. [isSure] is false for a commit without a task number beside it. */
class TaskChange(val entry: HistoryEntry, val change: Change, val isSure: Boolean)

/** The steps of the production branch, the newest one first. */
class History(val ref: String, val tip: String, val entries: List<HistoryEntry>, private val commits: Map<String, FlowCommit>) {
  fun entry(hash: String): HistoryEntry? = entries.firstOrNull { it.commit.hash == hash }

  /** The steps after [entry], the newest one first. */
  fun after(entry: HistoryEntry): List<HistoryEntry> = entries.takeWhile { it.commit.hash != entry.commit.hash }

  /**
   * The changes of [tasks], the newest one first. A merge of a task branch is one change. The commits without a task
   * number in the same step come too, as not sure: the user decides about them.
   */
  fun changes(tasks: Set<String>): List<TaskChange> = entries.flatMap { entry -> changes(entry, tasks) }

  private fun changes(entry: HistoryEntry, tasks: Set<String>): List<TaskChange> {
    val whole = entry.change ?: return emptyList()
    if (entry.commit.tasks.any { it in tasks }) return listOf(TaskChange(entry, whole, true))
    val own = entry.commits.mapTo(HashSet()) { it.hash }
    val covered = HashSet<String>()
    val found = mutableListOf<TaskChange>()
    for (commit in entry.commits) {
      if (commit.hash in covered || commit.parents.isEmpty()) continue
      val keys = if (commit.isMerge) mergedBranch(commit.subject)?.let(Tasks::find).orEmpty() else commit.tasks
      if (keys.none { it in tasks }) continue
      if (commit.isMerge) {
        val merged = reachable(commit.parents[1], reachable(commit.parents[0], emptySet()))
        // A task branch can bring commits of the production branch. The merge is then more than the task.
        if (!own.containsAll(merged)) continue
        covered += merged
      }
      found += TaskChange(entry, commit.change(), true)
    }
    if (found.isEmpty()) return emptyList()
    val others = entry.ownCommits.filter { it.hash !in covered && it.parents.isNotEmpty() && found.none { change -> change.change.hash == it.hash } }
    // The step has only this task, so the user can undo it in one piece.
    if (others.isEmpty()) return listOf(TaskChange(entry, whole, true))
    return found + others.filter { it.tasks.isEmpty() }.map { TaskChange(entry, it.change(), false) }
  }

  private fun reachable(from: String, without: Set<String>): Set<String> {
    val found = HashSet<String>()
    val open = ArrayDeque(listOf(from))
    while (open.isNotEmpty()) {
      val hash = open.removeLast()
      if (hash in without || !found.add(hash)) continue
      open += commits[hash]?.parents.orEmpty()
    }
    return found
  }

  companion object {
    const val LIMIT = 1000

    /** Reads the last [limit] steps of the production branch. */
    fun load(git: FlowGit, config: FlowConfig, limit: Int = LIMIT): History {
      val ref = productionRef(git, config)
      val tip = git.commit(ref) ?: throw FlowException(GitflowBundle.message("error.branch", config.production))
      val chain = git.text("rev-list", "--first-parent", "--max-count=${limit + 1}", tip).lines()
      val range = if (chain.size > limit) arrayOf(tip, "^${chain.last()}") else arrayOf(tip)
      val commits = parse(git.raw("log", "--topo-order", "--format=%H%x1f%P%x1f%an%x1f%at%x1f%s%x1f%b%x1e", *range)).associateByTo(LinkedHashMap()) { it.hash }
      val tags = tags(git)
      val seen = HashSet<String>()
      val entries = mutableListOf<HistoryEntry>()
      val order = commits.keys.withIndex().associate { it.value to it.index }
      for (hash in chain.take(limit).asReversed()) {
        val commit = commits[hash] ?: continue
        seen += hash
        val own = mutableListOf<FlowCommit>()
        val open = ArrayDeque(commit.parents.drop(1))
        while (open.isNotEmpty()) {
          val next = commits[open.removeLast()] ?: continue
          if (!seen.add(next.hash)) continue
          own += next
          open += next.parents
        }
        entries += HistoryEntry(commit, tags[hash].orEmpty(), own.sortedBy { order.getValue(it.hash) })
      }
      markUndone(entries)
      var version: String? = null
      for (entry in entries.asReversed()) {
        version = entry.tags.firstOrNull() ?: version
        entry.deliveredIn = version
      }
      return History(ref, tip, entries.asReversed(), commits)
    }

    /** The remote branch when it has all the local commits, else the local one. */
    private fun productionRef(git: FlowGit, config: FlowConfig): String {
      val local = "refs/heads/${config.production}"
      val remote = "refs/remotes/${config.origin}/${config.production}"
      if (git.commit(remote) == null) return local
      return if (git.commit(local) == null || git.isAncestor(local, remote)) remote else local
    }

    private fun parse(log: String): List<FlowCommit> = log.split('\u001e').mapNotNull { record ->
      val fields = record.trim('\n').split('\u001f')
      if (fields.size < 6) return@mapNotNull null
      FlowCommit(fields[0], fields[1].split(' ').filter { it.isNotEmpty() }, fields[2], Instant.ofEpochSecond(fields[3].toLong()), fields[4], fields[5].trim())
    }

    /** The version tags by their commit. An annotated tag has an object of its own. */
    private fun tags(git: FlowGit): Map<String, List<String>> =
      git.text("for-each-ref", "--format=%(refname:strip=2) %(objectname) %(*objectname)", "refs/tags").lines().mapNotNull { line ->
        val parts = line.split(' ')
        if (parts.size < 2) null else parts.getOrElse(2) { "" }.ifEmpty { parts[1] } to parts[0]
      }.groupBy({ it.first }, { it.second }).mapValues { (_, names) -> names.sortedByDescending { VersionNumber.parse(it) != null } }

    private fun markUndone(entries: List<HistoryEntry>) {
      val undone = HashSet<String>()
      // The targets of a commit that undoes something. An undo of this commit brings them back.
      val targets = HashMap<String, List<String>>()
      for ((index, entry) in entries.withIndex()) {
        for (commit in entry.commits.asReversed() + entry.commit) {
          val text = "${commit.subject}\n${commit.body}"
          val back = Marker.UNDO.find(text) + OTHER_UNDO.findAll(text).map { it.groupValues[1] }
          for (hash in back) {
            val restored = targets[hash]
            if (restored != null) undone -= restored.toSet() else undone += hash
          }
          val returned = Marker.RETURN.find(text).firstOrNull()
          val removed = if (returned == null) emptyList() else {
            val at = entries.indexOfFirst { it.commit.hash == returned }
            if (at < 0) emptyList() else entries.subList(at + 1, index).map { it.commit.hash }.filter { it !in undone }
          }
          undone += removed
          val all = back.filter { it !in targets } + removed
          if (all.isNotEmpty()) {
            targets[commit.hash] = all
            targets[entry.commit.hash] = targets[entry.commit.hash].orEmpty() + all
          }
          undone -= Marker.REDO.find(text).toSet()
        }
      }
      entries.forEach { it.isUndone = it.commit.hash in undone }
    }

    /** The text of `git revert`, and of the known scripts that revert the last hotfix. */
    private val OTHER_UNDO = Regex("""(?:This reverts commit|REVERT LAST HOTFIX) ([0-9a-f]{40})""")
    private val MERGED = Regex("""^Merge (?:remote-tracking )?branch(?:es)? '([^']+)'""")

    /** The branch that a merge brought, from its subject. */
    fun mergedBranch(subject: String): String? = MERGED.find(subject)?.groupValues?.get(1)

    private fun FlowCommit.change() = Change(hash, parents[0], isMerge, mergedBranch(subject)?.takeIf { isMerge } ?: subject, author, date)
  }
}

/** The lines in the commit messages of this plugin. With them, the IDE knows the state of each version later. */
enum class Marker(private val key: String) {
  UNDO("Gitflow-Undo"), REDO("Gitflow-Redo"), RETURN("Gitflow-Return");

  private val pattern = Regex("(?m)^$key: ([0-9a-f]{40})$")

  fun line(hash: String): String = "$key: $hash"
  fun find(text: String): List<String> = pattern.findAll(text).map { it.groupValues[1] }.toList()
}
