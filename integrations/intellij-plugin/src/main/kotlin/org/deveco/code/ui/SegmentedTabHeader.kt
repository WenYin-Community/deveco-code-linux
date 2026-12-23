package org.deveco.code.ui

import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.RoundRectangle2D
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.border.EmptyBorder

/** Segmented tab switcher matching the model settings Add-Model dialog's visual; AddModelDialog migration is a follow-up. */
class SegmentedTabHeader(labels: List<String>, private val onSelect: (Int) -> Unit) : JPanel() {
    private val buttons: List<TabButton> = labels.map { TabButton(it) }
    private var selected = 0

    init {
        require(labels.size >= 2) { "A segmented header needs at least two tabs" }
        layout = BoxLayout(this, BoxLayout.X_AXIS)
        isOpaque = false
        buttons.forEachIndexed { index, button ->
            button.addActionListener { select(index, fromUser = true) }
            add(button)
        }
        add(Box.createHorizontalGlue())
        selected = 0
    }

    /** Programmatic selection; does not re-fire [onSelect]. */
    fun setSelected(index: Int) {
        if (index in buttons.indices && index != selected) select(index, fromUser = false)
    }

    val selectedIndex: Int get() = selected

    private fun select(index: Int, fromUser: Boolean) {
        selected = index
        // Both states keep the default foreground for readability on either fill.
        buttons.forEach { it.foreground = TAB_FG }
        repaint()
        if (fromUser) onSelect(index)
    }

    override fun paint(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        // UCD: each segment is its own radius-4 rounded box; adjacent boxes
        // share the middle edge, so no extra divider is drawn.
        for (i in buttons.indices) {
            val b = buttons[i]
            val rect = segmentRect(b)
            g2.color = if (i == selected) TAB_ACTIVE_BG else TAB_INACTIVE_BG
            g2.fill(rect)
        }
        super.paint(g)
        for (i in buttons.indices) {
            g2.color = TAB_BORDER
            g2.draw(segmentRect(buttons[i]))
        }
        g2.dispose()
    }

    private fun segmentRect(button: JButton): RoundRectangle2D.Float = RoundRectangle2D.Float(
        button.x + 0.5f,
        button.y + 0.5f,
        button.width - 1f,
        button.height - 1f,
        CORNER_ARC,
        CORNER_ARC,
    )

    private inner class TabButton(text: String) : JButton(text) {
        init {
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            font = font.deriveFont(Font.PLAIN, 12f)
            isFocusPainted = false
            isContentAreaFilled = false
            isBorderPainted = false
            isOpaque = false
            border = EmptyBorder(2, 10, 2, 10)
            margin = java.awt.Insets(0, 0, 0, 0)
            foreground = TAB_FG
            preferredSize = Dimension(preferredSize.width, TAB_HEIGHT)
        }
    }

    companion object {
        // 4px corner radius (RoundRectangle2D takes the full arc diameter).
        private const val CORNER_ARC = 8f
        private const val TAB_HEIGHT = 28
        private val TAB_ACTIVE_BG = com.intellij.ui.JBColor(0xFFFFFF, 0x393B40)
        private val TAB_INACTIVE_BG = com.intellij.ui.JBColor(0xF7F8FA, 0x2B2D30)
        private val TAB_FG = com.intellij.ui.JBColor.foreground()
        private val TAB_BORDER = com.intellij.ui.JBColor(0xC4C4C4, 0x515151)
    }
}
