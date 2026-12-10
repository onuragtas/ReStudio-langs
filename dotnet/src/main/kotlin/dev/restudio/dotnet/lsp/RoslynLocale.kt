package dev.restudio.dotnet.lsp

import com.intellij.DynamicBundle
import java.util.Locale

/**
 * The language of the Roslyn LS messages.
 *
 * Without a `locale` in `initialize`, Roslyn LS 5.13 writes the diagnostics, the log and the header of a decompiled
 * file in the language of the operating system. The `locale` of `initialize` changes this language. The environment
 * variable `DOTNET_CLI_UI_LANGUAGE` has no effect on the server (LSP probe, cases roslyn-locale-default,
 * roslyn-locale-en-init, roslyn-locale-en-env and roslyn-locale-tr, on a system with the language tr_TR).
 *
 * The messages of a NuGet analyzer without translations, for example xunit.analyzers, stay in English.
 */
object RoslynLocale {
  /** The IETF language tag of the IDE language, for example `en` or `zh-CN`. */
  fun tag(locale: Locale = DynamicBundle.getLocale()): String =
    locale.toLanguageTag().takeUnless { it.isEmpty() || it == "und" } ?: Locale.ENGLISH.toLanguageTag()
}
