package dev.restudio.php.template

import com.intellij.codeInsight.template.TemplateActionContext
import com.intellij.codeInsight.template.TemplateContextType
import com.intellij.openapi.util.io.FileUtilRt
import dev.restudio.php.PhpBundle

/**
 * The live template context for *.php files. The file type is TextMate, thus the file name
 * is the only data that identifies the language.
 */
class PhpTemplateContextType : TemplateContextType(PhpBundle.message("template.context.name")) {
  override fun isInContext(templateActionContext: TemplateActionContext): Boolean =
    FileUtilRt.extensionEquals(templateActionContext.file.name, "php")
}
