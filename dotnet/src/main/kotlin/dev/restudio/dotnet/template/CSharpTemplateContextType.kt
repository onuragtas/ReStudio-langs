package dev.restudio.dotnet.template

import com.intellij.codeInsight.template.TemplateActionContext
import com.intellij.codeInsight.template.TemplateContextType
import com.intellij.openapi.util.io.FileUtilRt
import dev.restudio.dotnet.DotnetBundle

/**
 * The live template context for *.cs files. The file type is TextMate, thus the file name
 * is the only data that identifies the language.
 */
class CSharpTemplateContextType : TemplateContextType(DotnetBundle.message("template.context.name")) {
  override fun isInContext(templateActionContext: TemplateActionContext): Boolean =
    FileUtilRt.extensionEquals(templateActionContext.file.name, "cs")
}
