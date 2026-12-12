package dev.restudio.core.ide

import com.intellij.codeInsight.breadcrumbs.FileBreadcrumbsCollector
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.components.breadcrumbs.Crumb
import com.intellij.ui.components.breadcrumbs.StickyLineInfo
import com.intellij.xml.breadcrumbs.NavigatableCrumb

/**
 * Gives the breadcrumbs and the sticky lines of a file from its blocks ([BraceScopes]).
 *
 * A language server reports only the declarations, for example the classes and the functions. A sticky line also
 * shows the closures and the statements around the caret, for example `if`, `for` and a route group with a callback.
 *
 * [syntaxes] maps a file extension in lower case to the lexical rules of its language.
 */
open class BraceBreadcrumbsCollector(private val syntaxes: Map<String, BraceSyntax>) : FileBreadcrumbsCollector() {
  override fun handlesFile(virtualFile: VirtualFile): Boolean = syntax(virtualFile) != null

  override fun requiresProvider(): Boolean = false

  override fun watchForChanges(file: VirtualFile, editor: Editor, disposable: Disposable, changesHandler: Runnable) {
    editor.document.addDocumentListener(object : DocumentListener {
      override fun documentChanged(event: DocumentEvent) = changesHandler.run()
    }, disposable)
  }

  override fun computeCrumbs(virtualFile: VirtualFile, document: Document, offset: Int, forcedShown: Boolean?): Iterable<Crumb> {
    val syntax = syntax(virtualFile) ?: return emptyList()
    return BraceScopes.around(scopes(document, syntax), offset).map { BraceCrumb(document, it) }
  }

  override fun computeStickyLineInfos(file: VirtualFile, document: Document, offset: Int): List<StickyLineInfo> {
    val syntax = syntax(file) ?: return emptyList()
    return BraceScopes.around(scopes(document, syntax), offset).map { StickyLineInfo(it.headerOffset, it.endOffset, null) }
  }

  private fun syntax(file: VirtualFile): BraceSyntax? = file.extension?.lowercase()?.let(syntaxes::get)

  private class Cache(val stamp: Long, val syntax: BraceSyntax, val scopes: List<BraceScope>)

  private fun scopes(document: Document, syntax: BraceSyntax): List<BraceScope> {
    val stamp = document.modificationStamp
    document.getUserData(CACHE)?.takeIf { it.stamp == stamp && it.syntax === syntax }?.let { return it.scopes }
    val scopes = BraceScopes.find(document.immutableCharSequence, syntax)
    document.putUserData(CACHE, Cache(stamp, syntax, scopes))
    return scopes
  }

  private class BraceCrumb(private val document: Document, private val scope: BraceScope) : NavigatableCrumb {
    override fun getText(): String {
      val line = document.getLineNumber(scope.headerOffset)
      // `} else {` shows as `else`.
      val text = document.getText(TextRange(scope.headerOffset, document.getLineEndOffset(line))).trim()
        .removePrefix("}").removeSuffix("{").trim()
      return if (text.length > MAX_TEXT) text.take(MAX_TEXT - 1) + "…" else text
    }

    override fun getAnchorOffset(): Int = scope.headerOffset

    override fun getHighlightRange(): TextRange = TextRange(scope.headerOffset, scope.endOffset)

    override fun navigate(editor: Editor, withSelection: Boolean) {
      editor.caretModel.moveToOffset(scope.headerOffset)
      editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
    }
  }

  private companion object {
    val CACHE: Key<Cache> = Key.create("restudio.brace.scopes")
    const val MAX_TEXT = 60
  }
}
