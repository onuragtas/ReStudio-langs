package dev.restudio.go.template

import com.intellij.codeInsight.template.TemplateActionContext
import com.intellij.codeInsight.template.TemplateContextType
import com.intellij.openapi.util.io.FileUtilRt
import dev.restudio.go.GoBundle

/**
 * The live template context for *.go files. The file type is TextMate, thus the file name
 * is the only data that identifies the language.
 */
class GoTemplateContextType : TemplateContextType(GoBundle.message("template.context.name")) {
  override fun isInContext(templateActionContext: TemplateActionContext): Boolean =
    FileUtilRt.extensionEquals(templateActionContext.file.name, "go")
}
