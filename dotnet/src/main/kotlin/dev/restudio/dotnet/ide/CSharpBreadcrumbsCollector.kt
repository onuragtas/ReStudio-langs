package dev.restudio.dotnet.ide

import dev.restudio.core.ide.BraceBreadcrumbsCollector
import dev.restudio.core.ide.CSharpBraceSyntax

/** Gives the breadcrumbs and the sticky lines of a C# file from its blocks, also the lambdas and the statements. */
class CSharpBreadcrumbsCollector : BraceBreadcrumbsCollector(mapOf("cs" to CSharpBraceSyntax))
