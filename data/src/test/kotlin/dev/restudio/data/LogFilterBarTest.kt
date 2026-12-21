package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBLabel
import dev.restudio.data.logs.LogFilter
import dev.restudio.data.logs.ui.LogFilterBar

/** The filter bar of the log view. A saved filter made a stream show no columns, because its pill failed. */
class LogFilterBarTest : BasePlatformTestCase() {
  fun `test saved filters make pills with accessible names`() {
    val bar = LogFilterBar(project, { listOf("level", "source") }) {}
    bar.setFilters(listOf(LogFilter("source", "payment-gateway"), LogFilter("level", "3", negate = true), LogFilter("trace_id", null)))
    val pills = bar.components.filterIsInstance<JBLabel>()
    assertEquals(3, pills.size)
    assertEquals(listOf("source: payment-gateway", "NOT level: 3"), pills.take(2).map { it.text })
    pills.forEach { assertFalse(it.accessibleContext.accessibleName.isNullOrBlank()) }
  }
}
