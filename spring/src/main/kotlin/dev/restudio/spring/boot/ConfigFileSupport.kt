package dev.restudio.spring.boot

import com.intellij.lang.properties.codeInspection.unused.ImplicitPropertyUsageProvider
import com.intellij.lang.properties.psi.Property
import com.intellij.openapi.project.Project
import com.intellij.openapi.updateSettings.impl.pluginsAdvertisement.PluginAdvertiserSuppressor
import com.intellij.openapi.vfs.VirtualFile

/** Stops the "Unused property" warning in `application.properties`. Spring reads these keys, and [ConfigKeyInspection] checks them. */
class ConfigPropertyUsageProvider : ImplicitPropertyUsageProvider {
  override fun isUsed(property: Property): Boolean {
    val file = property.containingFile
    return ConfigFiles.isConfigFile(file) && ConfigMetadata.of(file)?.properties?.isNotEmpty() == true
  }
}

/** Stops the "Spring Boot configuration files are supported by IntelliJ IDEA" banner. This plugin supports them. */
class ConfigFileAdvertiserSuppressor : PluginAdvertiserSuppressor {
  override fun isSuppressedFor(project: Project, file: VirtualFile): Boolean = ConfigFiles.isConfigFile(file.name)
}
