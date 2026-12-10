package dev.restudio.dotnet

import dev.restudio.dotnet.lsp.RoslynLocale
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

/** Roslyn LS 5.13 takes a language tag such as `en` or `tr` in `initialize.locale` (LSP probe, case roslyn-locale-en-init). */
class RoslynLocaleTest {
  @Test
  fun `the locale is the language tag of the IDE language`() {
    assertEquals("en", RoslynLocale.tag(Locale.ENGLISH))
    assertEquals("tr-TR", RoslynLocale.tag(Locale.of("tr", "TR")))
    assertEquals("zh-CN", RoslynLocale.tag(Locale.SIMPLIFIED_CHINESE))
  }

  @Test
  fun `an empty locale gives English`() {
    assertEquals("en", RoslynLocale.tag(Locale.ROOT))
  }
}
