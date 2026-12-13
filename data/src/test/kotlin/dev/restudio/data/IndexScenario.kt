package dev.restudio.data

import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.search.DataObjectIndexer
import dev.restudio.data.search.DataObjectMatcher
import dev.restudio.data.search.IndexJson
import dev.restudio.data.search.SessionAccess
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertTrue
import kotlinx.coroutines.runBlocking

/** Builds the search index of a session and checks that the search finds the objects that a test made. */
object IndexScenario {
  /** [expected] maps a search text to the kind of the object that must be the first result. The search name must be the text. */
  fun check(session: DataSession, expected: Map<String, NodeKind>) {
    val access = object : SessionAccess {
      override suspend fun <T> use(block: (DataSession) -> T): T = block(session)
    }
    val built = runBlocking { DataObjectIndexer.build("scenario", access) }
    // The search reads the index from the disk, so the check uses the JSON form too.
    val index = IndexJson.read(IndexJson.write(built))
    assertEquals(built, index)
    for ((text, kind) in expected) {
      val matches = index.objects.mapNotNull { item -> DataObjectMatcher.weight(text, item)?.let { item to it } }.sortedByDescending { it.second }
      assertTrue("No result for $text in ${index.objects.map { it.searchName }}", matches.isNotEmpty())
      val best = matches.takeWhile { it.second == matches.first().second }.map { it.first }
      assertTrue("The first results for $text: ${best.map { it.node.kind to it.searchName }}",
                 best.any { it.node.kind == kind && it.searchName.equals(text, ignoreCase = true) })
    }
  }
}
