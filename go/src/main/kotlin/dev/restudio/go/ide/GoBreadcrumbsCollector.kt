package dev.restudio.go.ide

import dev.restudio.core.ide.BraceBreadcrumbsCollector
import dev.restudio.core.ide.GoBraceSyntax

/** Gives the breadcrumbs and the sticky lines of a Go file from its blocks, also the closures and the statements. */
class GoBreadcrumbsCollector : BraceBreadcrumbsCollector(mapOf("go" to GoBraceSyntax))
