package dev.restudio.php.lsp

import com.intellij.openapi.project.Project
import com.redhat.devtools.lsp4ij.client.LanguageClientImpl
import dev.restudio.php.settings.PhpLanguageServer
import dev.restudio.php.settings.PhpSettings
import dev.restudio.php.stubs.PhpExtraStubs
import java.nio.file.Path

/** Gives Intelephense the folder of [PhpExtraStubs]. It asks for its settings with `workspace/configuration`. */
class PhpLanguageClient(project: Project) : LanguageClientImpl(project) {
  override fun createSettings(): Any? {
    val settings = super.createSettings()
    if (PhpSettings.getInstance().languageServer != PhpLanguageServer.INTELEPHENSE) return settings
    val stubs = project.basePath?.let { PhpExtraStubs.directory(Path.of(it)) } ?: return settings
    return PhpExtraStubs.intelephenseSettings(settings, stubs.toString())
  }
}
