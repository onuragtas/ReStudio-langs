package dev.restudio.data.ai.agent

import javax.swing.text.AbstractDocument
import javax.swing.text.BoxView
import javax.swing.text.ComponentView
import javax.swing.text.Element
import javax.swing.text.IconView
import javax.swing.text.LabelView
import javax.swing.text.ParagraphView
import javax.swing.text.StyleConstants
import javax.swing.text.StyledEditorKit
import javax.swing.text.View
import javax.swing.text.ViewFactory

/**
 * A `StyledEditorKit` for the agent transcript. A `JTextPane` wraps at a space, but a long word without a space, such
 * as a file path or a grep pattern, makes the text wider than the panel. The panel then shows a horizontal scrollbar
 * and cuts the lines. This kit wraps a long word at any character, so every line stays in the width of the panel.
 */
class WrapEditorKit : StyledEditorKit() {
  private val factory = WrapColumnFactory()
  override fun getViewFactory(): ViewFactory = factory
}

private class WrapColumnFactory : ViewFactory {
  override fun create(element: Element): View = when (element.name) {
    AbstractDocument.ContentElementName -> WrapLabelView(element)
    AbstractDocument.ParagraphElementName -> ParagraphView(element)
    AbstractDocument.SectionElementName -> BoxView(element, View.Y_AXIS)
    StyleConstants.ComponentElementName -> ComponentView(element)
    StyleConstants.IconElementName -> IconView(element)
    else -> LabelView(element)
  }
}

/**
 * True when a vertical scroll position is at the bottom, within [slack] pixels. The transcript follows the output only
 * then, so a user who scrolls up to read is not pulled back down.
 */
internal fun atBottom(value: Int, visible: Int, maximum: Int, slack: Int): Boolean = value + visible >= maximum - slack

/** A text run whose smallest width is zero, so the paragraph can break it at any character. */
private class WrapLabelView(element: Element) : LabelView(element) {
  override fun getMinimumSpan(axis: Int): Float = when (axis) {
    X_AXIS -> 0f
    else -> super.getMinimumSpan(axis)
  }
}
