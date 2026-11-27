package org.deveco.code.settings.mcp

import com.intellij.json.JsonLanguage
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.LanguageTextField
import com.intellij.ui.components.JBLayeredPane
import com.intellij.util.ui.JBUI
import org.deveco.code.MyMessageBundle
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Toolkit
import javax.swing.JComponent

/**
 * Multiline JSON editor for the add/edit dialog that renders exactly like a
 * real .json file opened in the IDE: [LanguageTextField] backs the document
 * with an in-memory PSI file, so the full IntelliJ pipeline applies — editor
 * font and colors from the color scheme (setFontInheritedFromLAF(false) opts
 * out of the UI-font default), the JSON syntax highlighter, and the semantic
 * layer (annotator squiggles on invalid JSON).
 *
 * Frame: the multiline editor wraps itself in a scroll pane whose constructor
 * installs the editor's standard 1px frame. EditorTextField recreates the
 * editor on addNotify and again on any later validate() (e.g. the first click
 * on the box), and its revalidate stops at the editor's scroll pane (a
 * validate root), so no ancestor layout ever fires on recreation — the only
 * hook that runs on every editor (re)creation is [onEditorAdded], which also
 * re-applies everything below.
 *
 * Background: the LAF pushes the field/panel background into the editor
 * (EditorTextField.updateUI -> setBackground -> myEnforcedBgColor), painting
 * the editor area in a DIFFERENT color than the surrounding box — it reads as
 * a second frame. Pin the editor-scheme background on the field (so updateUI
 * stops overriding) and re-apply it to every recreated editor.
 *
 * Floating header ([headerProvider]): the copy/format strip is installed
 * through JBScrollPane.setStatusComponent, which the editor's own scroll pane
 * overrides to place the component into the editor's INTERNAL layered pane
 * (EditorImpl$PanelWithFloatingToolbar, STATUS_COMPONENT_LAYER) — the same
 * slot the IDE uses for its error/warning counter floating over the editor's
 * top-right corner. Its doLayout pins such components to the box's top-right
 * edge and shifts the vertical scrollbar below them. Being part of the
 * editor's own component tree, the strip is repainted with the editor and can
 * never be erased by editor repaints, and it costs no editor line space.
 *
 * Gray sample (FR-3): rendered as a block inlay at offset 0, i.e. painted BY
 * the editor inside the document area. A block inlay always occupies its own
 * visual line, so the caret can never sit ON the sample; instead the sample
 * follows the IDE placeholder pattern — shown while the text is empty AND the
 * editor is unfocused (no caret is painted then), removed the moment focus
 * enters so the caret blinks exactly at the sample's former position and
 * typed text starts from there.
 */
internal class JsonEditorField(project: Project, private val headerProvider: () -> JComponent) :
    LanguageTextField(JsonLanguage.INSTANCE, project, "", false) {

    private var sampleInlay: Inlay<*>? = null

    private val log = com.intellij.openapi.diagnostic.Logger.getInstance(JsonEditorField::class.java)

    init {
        isOpaque = false
        border = JBUI.Borders.empty(4, 8, 4, 8)
        // EditorTextField defaults to inheriting the UI (LAF) font, so the
        // embedded editor ignored the IDE's editor font settings; opt out to
        // make the content AND the sample inlay follow Settings > Editor >
        // Font, matching a real .json file.
        setFontInheritedFromLAF(false)
        background = editorSchemeBackground()
        addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) = updateSampleInlay()
        })
        addFocusListener(object : java.awt.event.FocusListener {
            override fun focusGained(e: java.awt.event.FocusEvent) {
                applyCaretRowHighlighting()
                updateSampleInlay()
            }

            override fun focusLost(e: java.awt.event.FocusEvent) {
                applyCaretRowHighlighting()
                updateSampleInlay()
            }
        })
    }

    override fun onEditorAdded(editor: Editor) {
        val editorEx = editor as? EditorEx ?: return
        editorEx.setBorder(null)
        editorEx.setBackgroundColor(editorSchemeBackground())
        applyCaretRowHighlighting()
        floatHeaderInEditorPane(editorEx)
        sampleInlay = null
        updateSampleInlay()
    }

    /**
     * Installs the floating copy/format strip into the editor's INTERNAL
     * layered pane — the scroll pane's parent (EditorImpl$
     * PanelWithFloatingToolbar, a JBLayeredPane), the same pane the IDE uses
     * for its floating error/warning counter over the editor's top-right
     * corner. The strip is added one layer above the scroll pane (layer 0;
     * sticky panel sits at 200, the scrollbar at 250), and the pane's doLayout
     * pins such components to the box's top-right edge and shifts the
     * scrollbar below them, so the editor text keeps its full height.
     *
     * Being a SIBLING of the scroll pane inside a layered pane is what makes
     * this stable: JLayeredPane.isOptimizedDrawingEnabled() is false, so any
     * editor repaint (whose root would otherwise stop at the opaque editor
     * component) is detected in JComponent._paintImmediately's ancestor walk
     * as "child obscured by an opaque higher-layer sibling" and the repaint is
     * promoted to the layered pane, which repaints the editor AND the strip —
     * the strip can never be erased by editor repaints and costs no editor
     * line space.
     */
    private fun floatHeaderInEditorPane(editorEx: EditorEx) {
        val layeredPane = editorEx.scrollPane.parent as? JBLayeredPane
        if (layeredPane == null) {
            log.warn(
                "MCP dialog: cannot install floating strip, scroll pane parent is " +
                    "${editorEx.scrollPane.parent?.javaClass?.name}",
            )
            return
        }
        // JBLayeredPane.add(Component, int) treats the int as an INDEX and logs
        // "Probably incorrect call" — the layer must go through the Object
        // constraints overload, where JLayeredPane treats an Integer as the
        // layer (the strip then paints above the scroll pane at layer 0).
        val layer: Any = 260
        layeredPane.add(headerProvider(), layer)
        log.info("MCP dialog: floating strip installed in ${layeredPane.javaClass.simpleName}")
    }

    /** Fallback for editor creations that bypass [onEditorAdded] (resetEditor). */
    internal fun stripInnerBorder() {
        (getEditor(false) as? EditorEx)?.setBorder(null)
    }

    /**
     * The caret-row highlight follows typing focus: on, like a real editor,
     * while focus is inside; off while the editor is unfocused (sample shown),
     * where the band painted below the sample read as a stray background row.
     * IntelliJ editors draw the row even without focus, hence the explicit
     * switch instead of leaving it on.
     */
    private fun applyCaretRowHighlighting() {
        val editorEx = getEditor(false) as? EditorEx ?: return
        editorEx.settings.isCaretRowShown = editorSubtreeHasFocus()
    }

    private fun updateSampleInlay() {
        val editorEx = getEditor(false) as? EditorEx ?: return
        // Focus-driven like every IDE placeholder: a block inlay always pushes
        // the caret below itself (editor model), so instead of showing both,
        // the sample vanishes the moment the editor gains focus — the caret
        // then blinks exactly where the sample's first line used to be, and
        // typed text starts from that spot. An unfocused empty editor paints
        // no caret at all, so the sample and the caret are never on screen
        // together.
        if (document.textLength == 0 && !editorSubtreeHasFocus()) {
            if (sampleInlay?.isValid != true) {
                val sample = MyMessageBundle.message("settings.mcp.dialog.sample")
                val font = editorEx.colorsScheme.getFont(EditorFontType.PLAIN)
                sampleInlay = editorEx.inlayModel.addBlockElement(
                    0,
                    false,
                    true,
                    0,
                    SampleRenderer(font, editorEx.lineHeight, sample.split('\n')),
                )
            }
        } else {
            sampleInlay?.let { if (it.isValid) it.dispose() }
            sampleInlay = null
        }
    }

    /** The real focus owner is the editor's inner content component; a plain
     *  hasFocus() on this field stays false while typing — test the subtree. */
    private fun editorSubtreeHasFocus(): Boolean {
        val owner = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        return owner != null && javax.swing.SwingUtilities.isDescendingFrom(owner, this)
    }

    private fun editorSchemeBackground(): Color = EditorColorsManager.getInstance().globalScheme.defaultBackground

    /** Draws the multi-line gray sample config inside the empty editor (UCD). */
    private class SampleRenderer(
        private val font: Font,
        private val lineHeight: Int,
        private val lines: List<String>,
    ) : EditorCustomElementRenderer {
        override fun calcWidthInPixels(inlay: Inlay<*>): Int {
            val metrics = Toolkit.getDefaultToolkit().getFontMetrics(font)
            return lines.maxOf { metrics.stringWidth(it) } + JBUI.scale(8)
        }

        override fun calcHeightInPixels(inlay: Inlay<*>): Int = lineHeight * lines.size

        override fun paint(inlay: Inlay<*>, g: Graphics, targetRegion: Rectangle, textAttributes: TextAttributes) {
            val g2 = g as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g2.color = JBColor.namedColor("Label.disabledForeground", JBColor(0x999999, 0x777777))
            g2.font = font
            val metrics = g2.fontMetrics
            lines.forEachIndexed { index, line ->
                val baseline = targetRegion.y + index * lineHeight + (lineHeight + metrics.ascent - metrics.descent) / 2
                g2.drawString(line, targetRegion.x + JBUI.scale(8), baseline)
            }
        }
    }
}
