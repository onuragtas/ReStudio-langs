package dev.restudio.core.ide

import com.intellij.testFramework.fixtures.BasePlatformTestCase

class BraceScopesTest : BasePlatformTestCase() {
  /** Returns the header lines of the scopes around the `|` mark. */
  private fun headers(code: String, syntax: BraceSyntax): List<String> {
    val offset = code.indexOf('|')
    val text = code.removeRange(offset, offset + 1)
    return BraceScopes.around(BraceScopes.find(text, syntax), offset).map { scope ->
      val end = text.indexOf('\n', scope.headerOffset).let { if (it < 0) text.length else it }
      text.substring(scope.headerOffset, end).trim()
    }
  }

  fun `test Go skips raw strings runes and comments`() {
    val code = """
      package main

      func handler(w http.ResponseWriter) {
      	r := '{'
      	s := "}"
      	q := `
      	}
      	`
      	// }
      	/* } */
      	for _, x := range xs {
      		if x > 0 {
      			go func() {
      				use(x)|
      			}()
      		} else {
      		}
      	}
      }
    """.trimIndent()
    assertEquals(listOf("func handler(w http.ResponseWriter) {", "for _, x := range xs {", "if x > 0 {", "go func() {"), headers(code, GoBraceSyntax))
  }

  fun `test C# skips verbatim raw and interpolated strings`() {
    // A Kotlin raw string cannot hold three quotes, so the C# code is a list of lines.
    val q = "\""
    val code = listOf(
      "namespace App",
      "{",
      "    public class Cart",
      "    {",
      "        public void Add()",
      "        {",
      "            var a = @${q}C:\\{$q;",
      "            var b = @${q}say $q$q}$q$q$q;",
      "            var c = \$${q}{x}}$q;",
      "            var d = $q$q$q",
      "            }",
      "            $q$q$q;",
      "            var e = '}';",
      "            Run(() =>",
      "            {",
      "                Use();|",
      "            });",
      "        }",
      "    }",
      "}",
    ).joinToString("\n")
    assertEquals(listOf("namespace App", "public class Cart", "public void Add()", "Run(() =>"), headers(code, CSharpBraceSyntax))
  }

  fun `test a script skips template literals`() {
    val code = """
      router.get('/a', async (req, res) => {
        const t = `
          }
        `
        if (ok) {
          send(res)|
        }
      })
    """.trimIndent()
    assertEquals(listOf("router.get('/a', async (req, res) => {", "if (ok) {"), headers(code, ScriptBraceSyntax))
  }

  fun `test a script follows the code in a template literal`() {
    val code = """
      function list(items) {
        const html = `<ul>${'$'}{items.map((i) => {
          return `<li class="${'$'}{i.on ? 'a' : 'b'}">${'$'}{i}</li>`
        }).join('')}</ul>`
        if (html) {
          return html|
        }
      }
    """.trimIndent()
    assertEquals(listOf("function list(items) {", "if (html) {"), headers(code, ScriptBraceSyntax))
  }

  fun `test a script skips regular expressions but not divisions`() {
    val code = """
      function clean(s, n) {
        const a = s.replace(/\{/g, '')
        const b = s.split(/[/}]/)
        const c = n / 2 / 3
        let i = 0
        i++ / 2
        if (/^'/.test(a)) {
          return b|
        }
      }
    """.trimIndent()
    assertEquals(listOf("function clean(s, n) {", "if (/^'/.test(a)) {"), headers(code, ScriptBraceSyntax))
  }

  fun `test CSS has no line comment but SCSS has one`() {
    val css = """
      .a {
        background: url(//host/a.png);
        color: red;|
      }
    """.trimIndent()
    assertEquals(listOf(".a {"), headers(css, CssBraceSyntax))
    val scss = """
      .a {
        // }
        .b {
          color: red;|
        }
      }
    """.trimIndent()
    assertEquals(listOf(".a {", ".b {"), headers(scss, ScssBraceSyntax))
  }

  fun `test a lone quote breaks only its line`() {
    val code = """
      func a() {
      	x := "open
      	if b {
      		c()|
      	}
      }
    """.trimIndent()
    assertEquals(listOf("func a() {", "if b {"), headers(code, GoBraceSyntax))
  }

  fun `test the collector shows else without the brace`() {
    val file = myFixture.configureByText("a.go", "package a\n\nfunc a() {\n\tif x {\n\t} else {\n\t\tb()\n\t}\n}\n")
    val collector = BraceBreadcrumbsCollector(mapOf("go" to GoBraceSyntax))
    assertTrue(collector.handlesFile(file.virtualFile))
    val document = myFixture.editor.document
    val offset = document.text.indexOf("b()")
    assertEquals(listOf("func a()", "else"), collector.computeCrumbs(file.virtualFile, document, offset, null).map { it.text })
    assertEquals(2, collector.computeStickyLineInfos(file.virtualFile, document, offset).size)
  }
}
