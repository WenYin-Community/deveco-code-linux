package org.deveco.code.settings.skillmarket

import com.intellij.ui.JBColor
import org.deveco.code.MyMessageBundle
import org.deveco.code.skill.market.MarketTagFilter
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.Box
import javax.swing.JButton
import javax.swing.JPanel

/** Filter chips (single-select); Updatable paints a blue dot when any loaded skill has an update. */
internal class MarketTagRow(initial: MarketTagFilter, private val onSelect: (MarketTagFilter) -> Unit) :
    JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)) {
    private var filter = initial
    private val plainChips = linkedMapOf(
        MarketTagFilter.ALL to chip(MyMessageBundle.message("skill.market.tag.all")),
        MarketTagFilter.HMOS to chip("HMOS"),
        MarketTagFilter.DEVECO to chip("DevEco"),
    )
    private val updatableChip = chip(MyMessageBundle.message("skill.market.tag.updatable"), withBadge = true)

    init {
        isOpaque = false
        border = javax.swing.border.EmptyBorder(0, 0, 8, 0)
        // Struts instead of FlowLayout hgap: this runtime adds the hgap
        // before the first component too, shifting every chip off the edge.
        plainChips.entries.forEachIndexed { index, (chipFilter, chip) ->
            if (index > 0) add(Box.createHorizontalStrut(CHIP_GAP))
            add(chip)
            chip.addActionListener { select(chipFilter) }
        }
        add(updatableChip)
        updatableChip.addActionListener { select(MarketTagFilter.UPDATABLE) }
        applySelection()
    }

    /** Blue dot on the Updatable chip while any loaded skill has an update. */
    fun setUpdatable(hasUpdatable: Boolean) {
        updatableChip.badgeOn = hasUpdatable
        updatableChip.repaint()
    }

    private fun chip(text: String, withBadge: Boolean = false): Chip = Chip(text, withBadge)

    private fun select(next: MarketTagFilter) {
        if (filter == next) return
        filter = next
        applySelection()
        onSelect(next)
    }

    private fun applySelection() {
        plainChips.forEach { (chipFilter, chip) -> chip.setMarked(chipFilter == filter) }
        updatableChip.setMarked(filter == MarketTagFilter.UPDATABLE)
    }

    /** Flat 24px toggle chip: bare text with the marked/unmarked text colors. */
    private class Chip(text: String, private val withBadge: Boolean) : JButton(text) {
        var badgeOn = false
        private var markedState = false

        init {
            isOpaque = false
            isFocusPainted = false
            isContentAreaFilled = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            margin = java.awt.Insets(0, 0, 0, 0)
            font = font.deriveFont(Font.PLAIN, 12f)
            // UCD: bare-text chips; the border carries only the 4/8/4/8 geometry.
            border = javax.swing.border.EmptyBorder(4, 8, 4, 8)
            updateVisual()
        }

        fun setMarked(selected: Boolean) {
            markedState = selected
            updateVisual()
        }

        private fun updateVisual() {
            foreground = if (markedState) MarketUi.PRIMARY_TEXT else MarketUi.SECONDARY_TEXT
        }

        override fun getPreferredSize(): Dimension {
            // The LAF inflates JButton preferred widths (min-width rules); the
            // UCD chip is the text plus an 8px pad per side in a fixed 24px row.
            val textWidth = getFontMetrics(font).stringWidth(text)
            return Dimension(textWidth + CHIP_PAD * 2, CHIP_HEIGHT)
        }

        override fun paintComponent(g: java.awt.Graphics) {
            super.paintComponent(g)
            if (withBadge && badgeOn) {
                val g2 = g as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = BADGE_COLOR
                g2.fillOval(width - BADGE_INSET - BADGE_SIZE, 1, BADGE_SIZE, BADGE_SIZE)
            }
        }
    }

    companion object {
        private const val CHIP_GAP = 5
        private const val CHIP_PAD = 8
        private const val CHIP_HEIGHT = 24
        private const val BADGE_SIZE = 6
        private const val BADGE_INSET = 5
        private val BADGE_COLOR = JBColor(Color(0x2476E0), Color(0x5893F5))
    }
}
