package dev.restudio.web.ide

import dev.restudio.core.ide.BraceBreadcrumbsCollector
import dev.restudio.core.ide.CssBraceSyntax
import dev.restudio.core.ide.ScriptBraceSyntax
import dev.restudio.core.ide.ScssBraceSyntax

/**
 * Gives the breadcrumbs and the sticky lines of the script and style files from their blocks.
 *
 * It leaves out JSX, TSX and Vue. Their markup text can hold a lone quote, for example `don't`, and the scanner would
 * then skip the code after it.
 */
class WebBreadcrumbsCollector : BraceBreadcrumbsCollector(
  listOf("ts", "mts", "cts", "js", "mjs", "cjs").associateWith { ScriptBraceSyntax } +
    mapOf("css" to CssBraceSyntax, "scss" to ScssBraceSyntax, "less" to ScssBraceSyntax),
)
